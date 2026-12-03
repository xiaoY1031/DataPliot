package com.example.harness.experiment;

import com.example.harness.llm.OpenAiCompatibleLlmClient;
import com.example.harness.llm.model.LlmMessage;
import com.example.harness.llm.model.LlmRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class ExperimentInfrastructureTest {
    @Test
    void recordsDeepSeekCacheFieldsWithoutGuessing(@TempDir Path directory) throws Exception {
        var store = new ExperimentResultStore(directory, new ObjectMapper());
        var recorder = new LlmExchangeRecorder(store, "deepseek-cache", true);
        var builder = RestClient.builder().requestInterceptor(recorder);
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(request -> {}).andRespond(withSuccess("{\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2,\"prompt_cache_hit_tokens\":4,\"prompt_cache_miss_tokens\":6},\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}", MediaType.APPLICATION_JSON));
        var client = new OpenAiCompatibleLlmClient("synthetic-key", "https://example.test", "mock", builder);
        client.complete(new LlmRequest(List.of(LlmMessage.user("synthetic")), List.of()));
        var metadata = new ObjectMapper().readTree(directory.resolve("snapshots/deepseek-cache/llm-1-metadata.json").toFile());
        assertEquals(4, metadata.path("cacheReadTokens").asInt());
        assertEquals(6, metadata.path("cacheMissTokens").asInt());
        assertEquals(4, metadata.path("cache_tokens").asInt());
        server.verify();
    }
    @Test
    void capturesActualSerializedBodyAndPreservesResponse() {
        var recorder = new LlmExchangeRecorder();
        var builder = RestClient.builder().requestInterceptor(recorder);
        var server = MockRestServiceServer.bindTo(builder).build();
        byte[][] received = new byte[1][];
        server.expect(request -> received[0] = ((org.springframework.mock.http.client.MockClientHttpRequest) request).getBodyAsBytes())
                .andRespond(withSuccess("{\"model\":\"mock\",\"system_fingerprint\":\"fp\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}", MediaType.APPLICATION_JSON));
        var client = new OpenAiCompatibleLlmClient("synthetic-key", "https://example.test", "mock", builder);
        assertEquals("ok", client.complete(new LlmRequest(List.of(LlmMessage.user("hello")), List.of())).assistantMessage().content());
        assertArrayEquals(received[0], recorder.exchanges().get(0).requestBody());
        assertEquals(200, recorder.exchanges().get(0).status());
        assertFalse(new String(recorder.exchanges().get(0).requestBody()).contains("synthetic-key"));
        server.verify();
    }

    @Test
    void persistsTransportBytesAndUnknownUsage(@TempDir Path directory) throws Exception {
        var store = new ExperimentResultStore(directory, new ObjectMapper());
        var recorder = new LlmExchangeRecorder(store, "trial-1", true);
        var builder = RestClient.builder().requestInterceptor(recorder);
        var server = MockRestServiceServer.bindTo(builder).build();
        byte[][] received = new byte[1][];
        server.expect(request -> received[0] = ((org.springframework.mock.http.client.MockClientHttpRequest) request).getBodyAsBytes())
                .andRespond(withSuccess("{\"model\":\"mock\",\"system_fingerprint\":\"fp\",\"usage\":{\"prompt_tokens\":12},\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}", MediaType.APPLICATION_JSON));
        var client = new OpenAiCompatibleLlmClient("synthetic-key", "https://example.test", "mock", builder);
        client.complete(new LlmRequest(List.of(LlmMessage.user("synthetic")), List.of()));
        var folder = directory.resolve("snapshots/trial-1");
        assertArrayEquals(received[0], java.nio.file.Files.readAllBytes(folder.resolve("llm-1-request.json")));
        assertTrue(store.verifyChecked(folder.resolve("request-1-TRANSPORT_ATTEMPTED.json")));
        assertTrue(store.verifyChecked(folder.resolve("request-1-RESPONSE_RECEIVED.json")));
        assertArrayEquals(recorder.exchanges().get(0).responseBody(), java.nio.file.Files.readAllBytes(folder.resolve("llm-1-response.json")));
        var metadata = new ObjectMapper().readTree(folder.resolve("llm-1-metadata.json").toFile());
        assertEquals("fp", metadata.path("systemFingerprint").asText());
        assertEquals(12, metadata.path("prompt_tokens").asInt());
        assertTrue(metadata.path("cache_tokens").isNull());
        assertFalse(java.nio.file.Files.readString(folder.resolve("llm-1-request.json")).contains("synthetic-key"));
        assertThrows(IllegalArgumentException.class, () -> new LlmExchangeRecorder(store, "trial-2", false));
        server.verify();
    }

    @Test
    void failedTransportLeavesRequestAndUncertainTrial(@TempDir Path directory) throws Exception {
        var store = new ExperimentResultStore(directory, new ObjectMapper());
        store.markStarted("trial-1");
        var recorder = new LlmExchangeRecorder(store, "trial-1", true);
        var builder = RestClient.builder().requestInterceptor(recorder);
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(request -> {}).andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withException(new java.io.IOException("synthetic failure")));
        var client = new OpenAiCompatibleLlmClient("synthetic-key", "https://example.test", "mock", builder);
        assertThrows(RuntimeException.class, () -> client.complete(new LlmRequest(List.of(LlmMessage.user("synthetic")), List.of())));
        var folder = directory.resolve("snapshots/trial-1");
        assertTrue(java.nio.file.Files.exists(folder.resolve("llm-1-request.json")));
        assertFalse(java.nio.file.Files.exists(folder.resolve("llm-1-response.json")));
        assertTrue(store.verifyChecked(folder.resolve("request-1-TRANSPORT_ATTEMPTED.json")));
        assertTrue(store.verifyChecked(folder.resolve("request-1-OUTCOME_UNKNOWN.json")));
        assertFalse(java.nio.file.Files.exists(folder.resolve("request-1-RESPONSE_RECEIVED.json")));
        var metadata = new ObjectMapper().readTree(folder.resolve("llm-1-metadata.json").toFile());
        assertEquals("IOException", metadata.path("errorType").asText());
        assertEquals(ExperimentResultStore.State.UNCERTAIN, store.state("trial-1"));
        server.verify();
    }

    @Test
    void httpErrorResponseIsPersisted(@TempDir Path directory) throws Exception {
        var store = new ExperimentResultStore(directory, new ObjectMapper());
        var recorder = new LlmExchangeRecorder(store, "trial-1", true);
        var builder = RestClient.builder().requestInterceptor(recorder);
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(request -> {}).andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withServerError().body("{\"error\":\"synthetic\"}").contentType(MediaType.APPLICATION_JSON));
        var client = new OpenAiCompatibleLlmClient("synthetic-key", "https://example.test", "mock", builder);
        assertThrows(RuntimeException.class, () -> client.complete(new LlmRequest(List.of(LlmMessage.user("synthetic")), List.of())));
        var folder = directory.resolve("snapshots/trial-1");
        assertTrue(java.nio.file.Files.exists(folder.resolve("llm-1-response.json")));
        var metadata = new ObjectMapper().readTree(folder.resolve("llm-1-metadata.json").toFile());
        assertEquals(500, metadata.path("httpStatus").asInt());
        assertEquals("HTTP_500", metadata.path("errorType").asText());
        server.verify();
    }

    @Test
    void scheduleAndRecoveryStateAreDeterministic(@TempDir Path directory) throws Exception {
        var runner = new ExperimentRunner();
        var cases = List.of("shop-count", "order-status-october-2026");
        var groups = List.of("A", "B", "C", "D");
        var schedule = runner.schedule("run", cases, 5, 42, groups);
        assertEquals(40, schedule.size());
        assertEquals(schedule, runner.schedule("run", cases, 5, 42, groups));
        assertEquals(40, schedule.stream().map(ExperimentRunner.TrialSpec::trialId).distinct().count());
        var store = new ExperimentResultStore(directory, new ObjectMapper());
        String id = schedule.get(0).trialId();
        assertEquals(ExperimentResultStore.State.NOT_STARTED, store.state(id));
        store.markStarted(id);
        assertEquals(ExperimentResultStore.State.UNCERTAIN, store.state(id));
        store.complete(id, Map.of("trialId", id, "status", "COMPLETED"));
        assertEquals(ExperimentResultStore.State.COMPLETED, store.state(id));
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        runner.execute(schedule.subList(0, 1), store, trial -> { calls.incrementAndGet(); throw new AssertionError(); });
        assertEquals(0, calls.get());
        store.markStarted(schedule.get(1).trialId());
        assertThrows(IllegalStateException.class, () -> runner.execute(schedule.subList(1, 2), store,
                trial -> { throw new AssertionError(); }));
    }

    @Test
    void unknownUsageIsNotZero() {
        var trial = new ExperimentRunner.TrialResult("id", "COMPLETED", "A", "case", "answer", 1,
                null, 5, null, null, List.of());
        var summary = new SkillAblationEvaluator().evaluate(List.of(trial));
        var stratum = (Map<?, ?>) summary.get("A/case");
        var prompt = (Map<?, ?>) stratum.get("promptTokens");
        assertNull(prompt.get("sum"));
        assertEquals(1L, prompt.get("unknownCount"));
        assertEquals("NOT_EVALUATED", stratum.get("semanticEvaluation"));
    }
}
