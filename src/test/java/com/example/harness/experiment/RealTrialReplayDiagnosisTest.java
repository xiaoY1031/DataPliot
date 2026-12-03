package com.example.harness.experiment;

import com.example.harness.experiment.security.ProtectedSnapshotStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class RealTrialReplayDiagnosisTest {
    @Test void replaySavedResponsesLocallyWithoutRealApi(@TempDir Path output) throws Exception {
        assumeTrue(System.getenv("DATAPILOT_DB_PASSWORD") != null && System.getenv("DATAPILOT_SNAPSHOT_KEY") != null);
        Path original = Path.of("experiment-runs/real-pilot-20261202-0906");
        assumeTrue(Files.exists(original.resolve("manifest.json")));
        var mapper = new ObjectMapper(); byte[] key = Base64.getDecoder().decode(System.getenv("DATAPILOT_SNAPSHOT_KEY"));
        var saved = new ProtectedSnapshotStore(new ExperimentResultStore(original, mapper), key);
        String id = "a873e966-4624-3d5a-9e9a-a0196c73b7c4";
        List<byte[]> responses = new ArrayList<>(); List<com.fasterxml.jackson.databind.JsonNode> requests = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            requests.add(mapper.readTree(saved.read(id + "-llm-" + i + "-request", ProtectedSnapshotStore.Classification.REDACTED)));
            responses.add(saved.read(id + "-llm-" + i + "-response", ProtectedSnapshotStore.Classification.REDACTED));
        }
        var count = new AtomicInteger(); var matching = new ArrayList<Boolean>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            int n = count.getAndIncrement(); var incoming = mapper.readTree(exchange.getRequestBody());
            if (n >= responses.size()) { exchange.sendResponseHeaders(500, -1); exchange.close(); return; }
            matching.add(new com.example.harness.experiment.security.SnapshotRedactor().redact(incoming).equals(requests.get(n)));
            byte[] body = responses.get(n); exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        try {
            assertThrows(IllegalStateException.class, () -> ExperimentCli.main(new String[]{"--mode=real", "--authorized=true", "--run-id=replay-local", "--output=" + output,
                    "--groups=D", "--cases=order-status-october-2026", "--repeats=1", "--base-url=http://127.0.0.1:" + server.getAddress().getPort()}));
            assertEquals(3, count.get());
            assertEquals(List.of(true, true, true), matching, "Replayed requests must match the saved redacted requests");
            Path run = output.resolve("replay-local"); var store = new ExperimentResultStore(run, mapper, key);
            com.fasterxml.jackson.databind.JsonNode failure = null;
            try (var files = Files.list(run.resolve("diagnostics"))) {
                for (Path file : files.filter(p -> p.toString().endsWith(".json")).toList()) {
                    var candidate = mapper.readTree(store.readSensitive(file));
                    if ("BUDGET_RESERVATION".equals(candidate.path("stage").asText())) failure = candidate;
                }
            }
            assertNotNull(failure);
            assertEquals("BUDGET_RESERVATION", failure.path("stage").asText());
            assertTrue(failure.path("message").asText().contains("Input token budget exhausted"));
            assertTrue(failure.path("stackTrace").asText().contains("PersistentBudget"));
            System.out.println("Local replay diagnostic: " + failure.path("message").asText());
            var before = mapper.readTree(run.resolve("budget/state.json").toFile());
            String deferred = before.path("activeTrial").asText();
            byte[] originalReport = Files.readAllBytes(run.resolve("final-experiment-report.md"));
            byte[] originalSummary = Files.readAllBytes(run.resolve("summary.json"));
            ExperimentCli.main(new String[]{"--mode=real", "--authorized=true", "--run-id=replay-local", "--output=" + output,
                    "--groups=D", "--cases=order-status-october-2026", "--repeats=1", "--base-url=http://127.0.0.1:" + server.getAddress().getPort(), "--defer-trial=" + deferred});
            assertEquals(3, count.get(), "The uncertain trial must not be sent again");
            var after = mapper.readTree(run.resolve("budget/state.json").toFile());
            assertEquals(before.path("requests"), after.path("requests")); assertEquals(before.path("prompt"), after.path("prompt"));
            assertTrue(after.path("activeTrial").isNull());
            assertEquals(ExperimentResultStore.State.UNCERTAIN, store.state(deferred));
            assertArrayEquals(originalReport, Files.readAllBytes(run.resolve("final-experiment-report.md")));
            assertArrayEquals(originalSummary, Files.readAllBytes(run.resolve("summary.json")));
            assertTrue(store.verifyChecked(run.resolve("recovery/deferred-" + deferred + ".json")));
            assertTrue(store.verifyChecked(run.resolve("recovery/budget-before-" + deferred + ".json")));
        } finally { server.stop(0); }
    }
}
