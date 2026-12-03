package com.example.harness.experiment;

import com.example.harness.experiment.security.ProtectedSnapshotStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class ProtectedSmokeCliTest {
    @Test void actualCliCompletesEncryptedBudgetedTrialAndRestarts(@TempDir Path root) throws Exception {
        byte[] key = new byte[32]; Arrays.fill(key, (byte) 7); String encoded = Base64.getEncoder().encodeToString(key);
        assertEquals(0, start(root, encoded, "first").waitFor());
        Path run = root.resolve("smoke-cli-test"); var mapper = new ObjectMapper(); var store = new ExperimentResultStore(run, mapper);
        assertTrue(store.verifyChecked(run.resolve("manifest.json")));
        var manifest = mapper.readTree(run.resolve("manifest.json").toFile());
        String id = manifest.path("schedule").get(0).path("trialId").asText();
        assertEquals("ENCRYPTED_REDACTED", manifest.path("protection").path("snapshotKind").asText());
        assertEquals(ExperimentResultStore.State.COMPLETED, store.state(id));
        var evidence = mapper.readTree(run.resolve("snapshots").resolve(id).resolve("http-evidence.json").toFile());
        assertEquals(3, evidence.path("requestsReceived").asInt());
        var snapshots = new ProtectedSnapshotStore(store, key);
        for (int call = 1; call <= 3; call++) {
            var request = mapper.readTree(snapshots.read(id + "-llm-" + call + "-request", ProtectedSnapshotStore.Classification.REDACTED));
            var response = mapper.readTree(snapshots.read(id + "-llm-" + call + "-response", ProtectedSnapshotStore.Classification.REDACTED));
            assertEquals(100, request.path("max_tokens").asInt()); assertTrue(response.path("choices").isArray());
            if (call == 1) assertTrue(request.path("messages").toString().contains("可用 Skills"));
            if (call == 2) assertTrue(request.path("messages").toString().contains("tool_call_id"));
        }
        var budget = mapper.readTree(run.resolve("budget/state.json").toFile());
        assertEquals(3, budget.path("requests").asInt()); assertEquals(30, budget.path("prompt").asInt()); assertEquals(15, budget.path("completion").asInt());
        assertFalse(budget.path("inFlight").asBoolean());
        assertTrue(Files.exists(run.resolve("snapshots").resolve(id).resolve("skill-events.json")));
        assertTrue(Files.exists(run.resolve("snapshots").resolve(id).resolve("token-usage.json")));
        Map<String,String> before = hashes(run.resolve("protected"));
        assertEquals(0, start(root, encoded, "restart").waitFor());
        assertEquals(before, hashes(run.resolve("protected")));
        assertEquals(3, mapper.readTree(run.resolve("budget/state.json").toFile()).path("requests").asInt());
        assertEquals(ExperimentResultStore.State.COMPLETED, store.state(id));
        try (var files = Files.walk(run)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String content = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
                assertFalse(content.contains(encoded)); assertFalse(content.contains("SYNTHETIC-TRANSPORT-KEY"));
            }
        }
        byte[] wrong = new byte[32]; Arrays.fill(wrong, (byte) 8);
        assertNotEquals(0, start(root, Base64.getEncoder().encodeToString(wrong), "wrong-key").waitFor());
    }
    private Process start(Path root, String key, String log) throws Exception {
        var args = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", System.getProperty("java.class.path"), ExperimentCli.class.getName(),
                "--mode=mock", "--protected-smoke=true", "--run-id=smoke-cli-test", "--output=" + root, "--groups=B", "--cases=shop-count", "--repeats=1");
        var builder = new ProcessBuilder(args).redirectErrorStream(true).redirectOutput(root.resolve(log + ".log").toFile());
        builder.environment().put("DATAPILOT_TEST_SNAPSHOT_KEY", key);
        Process child = builder.start(); assertTrue(child.waitFor(60, TimeUnit.SECONDS)); return child;
    }
    private Map<String,String> hashes(Path root) throws Exception {
        Map<String,String> result = new TreeMap<>();
        try (var files = Files.walk(root)) { for (Path file : files.filter(Files::isRegularFile).toList()) result.put(root.relativize(file).toString(), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))); }
        return result;
    }
}
