package com.example.harness.experiment;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class RealCliLocalIntegrationTest {
    @Test void actualRealBranchRunsOneTrialAgainstLoopback(@TempDir Path output) throws Exception {
        assumeTrue(System.getenv("DATAPILOT_DB_PASSWORD") != null, "Dedicated local test credentials not supplied");
        var count = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int n = count.incrementAndGet();
            String message = n % 2 == 1
                    ? "{\"role\":\"assistant\",\"content\":null,\"reasoning_content\":\"" + (n == 5 ? "word ".repeat(40000) : "test") + "\",\"tool_calls\":[{\"id\":\"t1\",\"type\":\"function\",\"function\":{\"name\":\"list_tables\",\"arguments\":\"{}\"}}]}"
                    : "{\"role\":\"assistant\",\"content\":\"店铺 " + (n == 2 ? "12" : "99") + " 家\"}";
            byte[] response = ("{\"model\":\"deepseek-flash\",\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"prompt_cache_hit_tokens\":0,\"prompt_cache_miss_tokens\":10},\"choices\":[{\"message\":" + message + "}]}" ).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(200, response.length);
            try (var body = exchange.getResponseBody()) { body.write(response); }
        });
        server.start();
        try {
            ExperimentCli.main(new String[]{"--mode=real", "--authorized=true", "--run-id=local-integration", "--output=" + output,
                    "--groups=B", "--cases=shop-count", "--repeats=1", "--base-url=http://127.0.0.1:" + server.getAddress().getPort()});
            assertEquals(2, count.get());
            assertTrue(Files.exists(output.resolve("local-integration/manifest.json")));
            assertTrue(Files.exists(output.resolve("local-integration/summary.json")));
            assertTrue(Files.exists(output.resolve("local-integration/budget/state.json")));
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            assertEquals(1, mapper.readTree(output.resolve("local-integration/summary.json").toFile()).path("completedTrials").asInt());
            var state = mapper.readTree(output.resolve("local-integration/budget/state.json").toFile());
            assertEquals(2, state.path("requests").asInt());
            assertEquals(20, state.path("prompt").asInt());
            assertEquals(10, state.path("completion").asInt());
            try (var files = Files.list(output.resolve("local-integration/protected"))) {
                assertEquals(6, files.filter(p -> p.toString().endsWith(".gcm")).count());
            }
            try (var files = Files.walk(output.resolve("local-integration"))) {
                for (Path path : files.filter(Files::isRegularFile).toList()) {
                    String bytes = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
                    assertFalse(bytes.contains("local-synthetic-key"), "Credential appeared in " + path.getFileName());
                    assertFalse(bytes.contains("店铺 12 家"), "Answer appeared without protection in " + path.getFileName());
                }
            }
            var summary = mapper.readTree(output.resolve("local-integration/summary.json").toFile());
            assertEquals(1, summary.path("groups").path("B/shop-count").path("answerStatusCounts").path("PASSED").asInt());
            assertTrue(Files.readString(output.resolve("local-integration/final-experiment-report.md")).contains("\"PASSED\" : 1"));
            String trialId = mapper.readTree(output.resolve("local-integration/manifest.json").toFile()).path("schedule").get(0).path("trialId").asText();
            var estimate = mapper.readTree(output.resolve("local-integration/snapshots/" + trialId + "/llm-1-estimate.json").toFile());
            long localTokens = estimate.path("localTokens").asLong();
            assertTrue(localTokens > 0);
            assertEquals(localTokens + (localTokens + 4) / 5 + 256, estimate.path("estimatedTokens").asLong());
            var resultStore = new ExperimentResultStore(output.resolve("local-integration"), mapper, java.util.Base64.getDecoder().decode(System.getenv("DATAPILOT_SNAPSHOT_KEY")));
            assertEquals("PASSED", resultStore.readCompleted(trialId).path("answerStatus").asText());
            ExperimentCli.main(new String[]{"--mode=real", "--authorized=true", "--run-id=local-wrong", "--output=" + output,
                    "--groups=B", "--cases=shop-count", "--repeats=1", "--base-url=http://127.0.0.1:" + server.getAddress().getPort()});
            assertEquals(4, count.get());
            var incorrect = mapper.readTree(output.resolve("local-wrong/summary.json").toFile());
            assertEquals(1, incorrect.path("groups").path("B/shop-count").path("answerStatusCounts").path("FAILED").asInt());
            assertTrue(Files.readString(output.resolve("local-wrong/final-experiment-report.md")).contains("\"FAILED\" : 1"));
            String wrongId = mapper.readTree(output.resolve("local-wrong/manifest.json").toFile()).path("schedule").get(0).path("trialId").asText();
            var wrongStore = new ExperimentResultStore(output.resolve("local-wrong"), mapper, java.util.Base64.getDecoder().decode(System.getenv("DATAPILOT_SNAPSHOT_KEY")));
            assertEquals("FAILED", wrongStore.readCompleted(wrongId).path("answerStatus").asText());
            assertThrows(IllegalStateException.class, () -> ExperimentCli.main(new String[]{"--mode=real", "--authorized=true", "--run-id=local-oversize", "--output=" + output,
                    "--groups=B", "--cases=shop-count", "--repeats=1", "--base-url=http://127.0.0.1:" + server.getAddress().getPort()}));
            assertEquals(5, count.get(), "Oversized second request must not reach HTTP server");
            var oversizeBudget = mapper.readTree(output.resolve("local-oversize/budget/state.json").toFile());
            assertEquals(1, oversizeBudget.path("requests").asInt());
            assertTrue(Files.exists(output.resolve("local-oversize/final-experiment-report.md")));
        } finally { server.stop(0); }
    }
}
