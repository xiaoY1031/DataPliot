package com.example.harness.experiment;

import com.example.harness.experiment.security.ProtectedSnapshotStore;
import com.example.harness.experiment.readiness.*;
import com.example.harness.llm.OpenAiCompatibleLlmClient;
import com.example.harness.skill.LoadSkillTool;
import com.example.harness.skill.SkillLoader;
import com.example.harness.tool.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class ProtectedRuntimeIntegrationTest {
    @Test void runtimeWritesEncryptedRedactedBodiesWithoutFallback(@TempDir Path root) throws Exception {
        var mapper = new ObjectMapper(); byte[] key = new byte[32]; Arrays.fill(key, (byte) 3);
        var store = new ExperimentResultStore(root, mapper); var protectedStore = new ProtectedSnapshotStore(store, key);
        var recorder = new LlmExchangeRecorder(store, "trial-1", protectedStore);
        var builder = RestClient.builder().requestInterceptor(recorder); var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(request -> {}).andRespond(withSuccess("{\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":1},\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"t1\",\"type\":\"function\",\"function\":{\"name\":\"list_tables\",\"arguments\":\"{}\"}}]}}]}", MediaType.APPLICATION_JSON));
        server.expect(request -> {}).andRespond(withSuccess("{\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":1},\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"done\"}}]}", MediaType.APPLICATION_JSON));
        var loader = new SkillLoader("skills"); var registered = new ArrayList<AgentTool>(); registered.add(new LoadSkillTool(loader));
        for (String name : AgentExecutionProfile.DATABASE_TOOLS) registered.add(new AgentTool() {
            public ToolDefinition definition() { return new ToolDefinition(name, "synthetic", Map.of("type", "object")); }
            public ToolResult execute(ToolInvocation i) { return ToolResult.success("synthetic result"); }
        });
        var registry = new ToolRegistry(registered); var profile = AgentExecutionProfile.forGroup("A");
        var limits = new BudgetLimits(1, 1, 2, 100, 20, 100, 2, java.time.Duration.ofMinutes(1), java.time.Duration.ofMinutes(5));
        var budget = new PersistentBudget(store, limits, 5); budget.beginTrial("trial-1", false);
        var client = new PersistentBudgetedLlmClient(new OpenAiCompatibleLlmClient("synthetic-key", "http://127.0.0.1", "mock", builder), budget, "trial-1");
        var runtime = new ExperimentAgentRuntime(client, new ExperimentToolExecutor(new ToolExecutor(registry, mapper)), new ScopedToolSet(registry, profile), new SkillProvisioner(loader, Path.of("skills")), mapper);
        assertEquals("done", runtime.run("trial-1", profile, "system", "synthetic-question").answer());
        budget.endTrial("trial-1");
        assertEquals(2, new PersistentBudget(store, limits, 5).snapshot().requests);
        String first = new String(protectedStore.read("trial-1-llm-1-request", ProtectedSnapshotStore.Classification.REDACTED), StandardCharsets.UTF_8);
        assertTrue(first.contains("synthetic-question"));
        assertEquals(5, mapper.readTree(first).path("max_tokens").asInt());
        assertTrue(Files.exists(root.resolve("protected/trial-1-llm-2-response-redacted.gcm")));
        assertFalse(Files.exists(root.resolve("snapshots/trial-1/llm-1-request.json")));
        try (var files = Files.walk(root)) {
            for (Path path : files.filter(Files::isRegularFile).toList()) {
                String content = new String(Files.readAllBytes(path), StandardCharsets.ISO_8859_1);
                assertFalse(content.contains("synthetic-key")); assertFalse(content.contains("synthetic-question"));
            }
        }
        byte[] wrong = new byte[32]; Arrays.fill(wrong, (byte) 4);
        assertThrows(java.security.GeneralSecurityException.class, () -> new ProtectedSnapshotStore(store, wrong).read("trial-1-llm-1-request", ProtectedSnapshotStore.Classification.REDACTED));
        server.verify();
    }
}
