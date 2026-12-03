package com.example.harness.experiment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SupplementalLocalIntegrationTest {
    @Test void independentSupplementUsesOriginalBudgetAndScope(@TempDir Path root) throws Exception {
        assumeTrue(System.getenv("DATAPILOT_DB_PASSWORD") != null && System.getenv("DATAPILOT_SNAPSHOT_KEY") != null);
        Path original = Path.of("experiment-runs/real-pilot-20261202-0906");
        assumeTrue(Files.exists(original.resolve("manifest.json")));
        String originalId = "a873e966-4624-3d5a-9e9a-a0196c73b7c4";
        var mapper = new ObjectMapper(); byte[] key = Base64.getDecoder().decode(System.getenv("DATAPILOT_SNAPSHOT_KEY"));
        Path run = root.resolve("real-pilot-20261202-0906"); Files.createDirectories(run);
        var parent = new ExperimentResultStore(run, mapper, key);
        var manifest = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(original.resolve("manifest.json").toFile());
        manifest.put("mode", "REAL_PATH_LOOPBACK_TEST"); parent.writeChecked(run.resolve("manifest.json"), mapper.writeValueAsBytes(manifest));
        Files.createDirectories(run.resolve("budget"));
        Path budgetSource = original.resolve("recovery/budget-before-attempt-fc0103c7-ed4e-470f-916e-6904bcb0b58e.json");
        if (!Files.exists(budgetSource)) budgetSource = original.resolve("budget/state.json");
        Files.copy(budgetSource, run.resolve("budget/state.json"));
        Files.copy(budgetSource.resolveSibling(budgetSource.getFileName() + ".sha256"), run.resolve("budget/state.json.sha256"));
        for (String name : new String[]{"trials/" + originalId + ".started",
                "recovery/deferred-" + originalId + ".json", "recovery/deferred-" + originalId + ".json.sha256",
                "recovery/budget-before-" + originalId + ".json", "recovery/budget-before-" + originalId + ".json.sha256"}) {
            Path dest = run.resolve(name); Files.createDirectories(dest.getParent()); Files.copy(original.resolve(name), dest);
        }
        var prior = mapper.readTree(run.resolve("budget/state.json").toFile());
        var count = new AtomicInteger(); var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes(); int n = count.incrementAndGet();
            String msg = n == 1 ? "{\"role\":\"assistant\",\"content\":null,\"reasoning_content\":\"test\",\"tool_calls\":[{\"id\":\"t1\",\"type\":\"function\",\"function\":{\"name\":\"load_skill\",\"arguments\":\"{\\\"name\\\":\\\"database-exploration\\\"}\"}}]}"
                    : n == 2 ? "{\"role\":\"assistant\",\"content\":null,\"reasoning_content\":\"test\",\"tool_calls\":[{\"id\":\"t2\",\"type\":\"function\",\"function\":{\"name\":\"list_tables\",\"arguments\":\"{}\"}}]}"
                    : "{\"role\":\"assistant\",\"content\":\"Synthetic result\"}";
            byte[] body = ("{\"model\":\"deepseek-flash\",\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"prompt_cache_hit_tokens\":0,\"prompt_cache_miss_tokens\":10},\"choices\":[{\"message\":" + msg + "}]}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(200, body.length); try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        try {
            ExperimentCli.main(new String[]{"--mode=real", "--authorized=true", "--run-id=real-pilot-20261202-0906", "--output=" + root,
                    "--base-url=http://127.0.0.1:" + server.getAddress().getPort(), "--supplement-trial=" + originalId, "--confirm-duplicate-cost=true"});
            assertEquals(3, count.get());
            var after = mapper.readTree(run.resolve("budget/state.json").toFile());
            assertEquals(prior.path("requests").asInt() + 3, after.path("requests").asInt());
            assertEquals(prior.path("prompt").asLong() + 30, after.path("prompt").asLong());
            assertEquals(prior.path("trials"), after.path("trials")); assertEquals(1, after.path("attempts").asInt());
            assertEquals(ExperimentResultStore.State.UNCERTAIN, parent.state(originalId));
            Path attempt; try (var entries = Files.list(run.resolve("attempts"))) { attempt = entries.findFirst().orElseThrow(); }
            var attemptManifest = mapper.readTree(attempt.resolve("manifest.json").toFile());
            assertEquals(originalId, attemptManifest.path("originalTrialId").asText()); assertEquals(60_000, attemptManifest.path("inputEstimateLimit").asInt());
            var attemptStore = new ExperimentResultStore(attempt, mapper, key);
            assertEquals(ExperimentResultStore.State.COMPLETED, attemptStore.state(attempt.getFileName().toString()));
            assertThrows(IllegalStateException.class, () -> ExperimentCli.main(new String[]{"--mode=real", "--authorized=true", "--run-id=real-pilot-20261202-0906", "--output=" + root,
                    "--base-url=http://127.0.0.1:" + server.getAddress().getPort(), "--supplement-trial=" + originalId, "--confirm-duplicate-cost=true"}));
            assertEquals(3, count.get());
        } finally { server.stop(0); }
    }
}
