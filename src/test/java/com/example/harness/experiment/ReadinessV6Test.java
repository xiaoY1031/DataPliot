package com.example.harness.experiment;

import com.example.harness.experiment.readiness.*;
import com.example.harness.experiment.security.*;
import com.example.harness.llm.model.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(OutputCaptureExtension.class)
class ReadinessV6Test {
    private BudgetLimits limits(int requests, long prompt) { return new BudgetLimits(2, 1, requests, prompt, 100, 200, 2, Duration.ofSeconds(5), Duration.ofSeconds(30)); }

    @Test void localTransportUsesProtocolAndRejectsExternal(@TempDir Path root, CapturedOutput output) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String[] authorization = new String[1];
        server.createContext("/chat/completions", exchange -> {
            authorization[0] = exchange.getRequestHeaders().getFirst("Authorization");
            byte[] data = "{\"model\":\"mock\",\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":3},\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(200, data.length);
            try (var stream = exchange.getResponseBody()) { stream.write(data); }
        }); server.start();
        try {
            var probe = new LocalTransportProbe();
            assertThrows(IllegalArgumentException.class, () -> probe.create("https://example.com", "model", Duration.ofSeconds(1), "synthetic"));
            var client = probe.create("http://127.0.0.1:" + server.getAddress().getPort(), "mock", Duration.ofSeconds(2), "synthetic-key");
            var response = client.complete(new LlmRequest(List.of(LlmMessage.user("synthetic")), List.of()));
            assertEquals("ok", response.assistantMessage().content());
            assertEquals(2, response.usage().promptTokens());
            assertEquals("Bearer synthetic-key", authorization[0]);
            try (var files = Files.walk(root)) { assertEquals(0, files.filter(Files::isRegularFile).count()); }
            assertFalse(output.toString().contains("synthetic-key"));
        } finally { server.stop(0); }
    }

    @Test void encryptionRedactionAndIntegrity(@TempDir Path root) throws Exception {
        byte[] key = new byte[32]; Arrays.fill(key, (byte) 1);
        var mapper = new ObjectMapper();
        var raw = mapper.readTree("{\"Authorization\":\"synthetic-secret\",\"Cookie\":\"synthetic-secret\",\"nested\":{\"api_key\":\"synthetic-secret\",\"password\":\"synthetic-secret\",\"value\":42}}");
        byte[] redacted = mapper.writeValueAsBytes(new SnapshotRedactor().redact(raw));
        assertFalse(new String(redacted, StandardCharsets.UTF_8).contains("synthetic-secret"));
        var encrypted = new ProtectedSnapshotStore(new ExperimentResultStore(root, mapper), key);
        encrypted.write("test", redacted, ProtectedSnapshotStore.Classification.REDACTED);
        assertArrayEquals(redacted, encrypted.read("test", ProtectedSnapshotStore.Classification.REDACTED));
        Path file = root.resolve("protected/test-redacted.gcm"); byte[] bytes = Files.readAllBytes(file);
        assertFalse(new String(bytes, StandardCharsets.UTF_8).contains("synthetic-secret"));
        byte[] wrong = new byte[32]; Arrays.fill(wrong, (byte) 2);
        assertThrows(java.security.GeneralSecurityException.class, () -> new SnapshotCipher(wrong).decrypt(bytes, "test:REDACTED".getBytes(StandardCharsets.UTF_8)));
        bytes[bytes.length - 1] ^= 1;
        assertThrows(java.security.GeneralSecurityException.class, () -> new SnapshotCipher(key).decrypt(bytes, "test:REDACTED".getBytes(StandardCharsets.UTF_8)));
        Files.write(file, bytes);
        assertThrows(java.io.IOException.class, () -> encrypted.read("test", ProtectedSnapshotStore.Classification.REDACTED));
        assertThrows(IllegalArgumentException.class, () -> new ProtectedSnapshotStore(new ExperimentResultStore(root, mapper), null));
    }

    @Test void budgetWrapsActualLocalHttpAndPreventsSecondSend() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0); var calls = new AtomicInteger();
        server.createContext("/chat/completions", exchange -> {
            calls.incrementAndGet(); byte[] data = "{\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":1},\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(200, data.length);
            try (var out = exchange.getResponseBody()) { out.write(data); }
        }); server.start();
        try {
            var budget = new BudgetController(limits(2, 5)); budget.beginTrial(false);
            var client = new BudgetedLlmClient(new LocalTransportProbe().create("http://127.0.0.1:" + server.getAddress().getPort(), "mock", Duration.ofSeconds(2), "synthetic"), budget);
            client.complete(new LlmRequest(List.of(), List.of()));
            assertThrows(IllegalStateException.class, () -> client.complete(new LlmRequest(List.of(), List.of())));
            assertEquals(1, calls.get());
        } finally { server.stop(0); }
    }

    @Test void budgetsStopBeforeAnotherRequestAndUnknownIsNotZero() {
        var budget = new BudgetController(limits(2, 5)); budget.beginTrial(false);
        AtomicInteger calls = new AtomicInteger();
        var client = new BudgetedLlmClient(request -> { calls.incrementAndGet(); return new LlmResponse(LlmMessage.assistant("ok", List.of()), "stop", "mock", new LlmUsage(5, 1, 6)); }, budget);
        client.complete(new LlmRequest(List.of(), List.of()));
        assertThrows(IllegalStateException.class, () -> client.complete(new LlmRequest(List.of(), List.of())));
        assertEquals(1, calls.get()); assertTrue(budget.isTripped());
        var unknown = new BudgetController(limits(2, 50)); unknown.beginTrial(false);
        unknown.beforeRequest(); unknown.afterResponse(null, 1L);
        assertTrue(unknown.isUncertain()); assertThrows(IllegalStateException.class, unknown::beforeRequest);
        var trialLimit = new BudgetController(limits(2, 50)); trialLimit.beginTrial(false); trialLimit.endTrial(); trialLimit.beginTrial(false); trialLimit.endTrial();
        assertThrows(IllegalStateException.class, () -> trialLimit.beginTrial(false));
        var requestLimit = new BudgetController(limits(1, 50)); requestLimit.beginTrial(false); requestLimit.beforeRequest(); requestLimit.afterResponse(1L, 1L);
        assertThrows(IllegalStateException.class, requestLimit::beforeRequest);
    }

    @Test void gateAndSmokeRejectMissingOrPending() {
        var gate = new ReadinessGate(); var limits = limits(4, 500);
        var pending = new ReadinessGate.Configuration(true, true, "SYNTHETIC_KEY", true, true, "key-id", 7, limits, true, true, List.of("order-status-october-2026"), Map.of("order-status-october-2026", "GOLD_PENDING"));
        assertThrows(IllegalStateException.class, () -> gate.validate(pending));
        var unauthorized = new ReadinessGate.Configuration(true, false, "SYNTHETIC_KEY", true, true, "key-id", 7, limits, true, true, List.of("x"), Map.of("x", "VERIFIED"));
        assertThrows(IllegalStateException.class, () -> gate.validate(unauthorized));
        var missingKey = new ReadinessGate.Configuration(true, true, "SYNTHETIC_KEY", false, true, "key-id", 7, limits, true, true, List.of("x"), Map.of("x", "VERIFIED"));
        assertThrows(IllegalStateException.class, () -> gate.validate(missingKey));
        var good = new ReadinessGate.Configuration(true, true, "SYNTHETIC_KEY", true, true, "key-id", 7, limits, true, true, List.of("x"), Map.of("x", "VERIFIED"));
        assertDoesNotThrow(() -> gate.validate(good));
        assertDoesNotThrow(() -> new SmokeConfiguration("smoke-example", List.of("x"), 1, limits));
        assertThrows(IllegalArgumentException.class, () -> new SmokeConfiguration("pilot", List.of("x"), 40, limits));
    }

    @Test void timeoutAttemptAndUncertainRequestFailClosed() {
        var now = new java.util.concurrent.atomic.AtomicLong(0);
        var time = new BudgetController(limits(2, 50), now::get); time.beginTrial(false);
        now.set(Duration.ofSeconds(6).toNanos());
        assertThrows(IllegalStateException.class, time::beforeRequest);
        var attempts = new BudgetController(limits(2, 50)); attempts.beginTrial(true); attempts.endTrial();
        assertThrows(IllegalStateException.class, () -> attempts.beginTrial(true));
        var unresolved = new BudgetController(limits(2, 50)); unresolved.beginTrial(false); unresolved.beforeRequest(); unresolved.markUncertain();
        assertTrue(unresolved.isUncertain()); assertEquals(1, unresolved.requestsSentOrReserved());
        assertThrows(IllegalStateException.class, unresolved::beforeRequest);
        assertThrows(IllegalStateException.class, unresolved::endTrial);
    }

    @Test void actualCliRefusesRealBeforeOpeningRunDirectory(@TempDir Path root) {
        var denied = assertThrows(IllegalArgumentException.class, () -> ExperimentCli.main(new String[]{"--mode=real", "--output=" + root}));
        assertTrue(denied.getMessage().contains("authorization"));
        var pending = assertThrows(IllegalArgumentException.class, () -> ExperimentCli.main(new String[]{"--mode=real", "--authorized=true", "--run-id=gate-test", "--base-url=https://example.com", "--cases=order-status-october-2026", "--output=" + root}));
        assertTrue(pending.getMessage().contains("DeepSeek or a loopback"));
        try (var contents = Files.list(root)) { assertEquals(0, contents.count()); } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
    }
}
