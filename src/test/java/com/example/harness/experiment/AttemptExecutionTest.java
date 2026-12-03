package com.example.harness.experiment;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class AttemptExecutionTest {
    @Test
    void executesOnlySelectedAttemptAndPreservesOriginal(@TempDir Path root) throws Exception {
        String trialId = createUncertain(root);
        var mapper = new ObjectMapper(); Path run = root.resolve("run");
        Map<String, String> before = originalHashes(run);
        var manager = new UncertainTrialManager(run, mapper);
        var created = manager.decide(trialId, "RETRY_NEW_ATTEMPT", "synthetic retry", true);
        String id = (String) created.get("attemptId");
        var attempts = new AttemptManager(run, mapper);
        assertEquals("CREATED_NOT_EXECUTED", attempts.status(id));
        assertEquals(1, attempts.list().size());
        var result = attempts.execute(id);
        assertEquals("COMPLETED", result.get("status"));
        assertEquals(trialId, result.get("originalTrialId"));
        Path attempt = run.resolve("attempts").resolve(id);
        assertTrue(Files.exists(attempt.resolve("snapshots").resolve(id).resolve("llm-1-request.json")));
        assertTrue(Files.exists(attempt.resolve("snapshots").resolve(id).resolve("skill-events.json")));
        assertTrue(Files.exists(attempt.resolve("snapshots").resolve(id).resolve("token-usage.json")));
        assertEquals(before, originalHashes(run));
        assertEquals(ExperimentResultStore.State.UNCERTAIN, new ExperimentResultStore(run, mapper).state(trialId));
        assertThrows(IllegalStateException.class, () -> attempts.execute(id));
        assertEquals(3, ((List<?>) attempts.detail(id).get("audit")).size());
    }

    @Test
    void crashLeavesAttemptUncertainAndBlocksReexecution(@TempDir Path root) throws Exception {
        String trialId = createUncertain(root); Path run = root.resolve("run"); var mapper = new ObjectMapper();
        String id = (String) new UncertainTrialManager(run, mapper).decide(trialId, "RETRY_NEW_ATTEMPT", "synthetic crash", true).get("attemptId");
        try (var watcher = FileSystems.getDefault().newWatchService()) {
            root.register(watcher, StandardWatchEventKinds.ENTRY_CREATE);
            Process child = start(root, "com.example.harness.experiment.UncertainTrialCli", "attempt-running", "--run=" + run, "--action=execute-attempt", "--attempt=" + id);
            waitReady(watcher, child, "attempt-running.ready");
            assertEquals("RUNNING", new AttemptManager(run, mapper).status(id));
            child.toHandle().destroyForcibly(); assertTrue(child.waitFor(10, TimeUnit.SECONDS));
        }
        var attempts = new AttemptManager(run, mapper);
        assertEquals("UNCERTAIN", attempts.status(id));
        assertThrows(IllegalStateException.class, () -> attempts.execute(id));
        assertEquals("ABANDONED", attempts.abandon(id, "synthetic cleanup").get("status"));
        assertEquals(ExperimentResultStore.State.UNCERTAIN, new ExperimentResultStore(run, mapper).state(trialId));
    }

    @Test
    void knownFailureBeforeAnyRequestIsRecorded(@TempDir Path root) throws Exception {
        String trialId = createUncertain(root); Path run = root.resolve("run"); var mapper = new ObjectMapper();
        String id = (String) new UncertainTrialManager(run, mapper).decide(trialId, "RETRY_NEW_ATTEMPT", "synthetic failure", true).get("attemptId");
        Process child = start(root, "com.example.harness.experiment.UncertainTrialCli", "attempt-fail", "--run=" + run, "--action=execute-attempt", "--attempt=" + id);
        assertTrue(child.waitFor(30, TimeUnit.SECONDS)); assertNotEquals(0, child.exitValue());
        var attempts = new AttemptManager(run, mapper);
        assertEquals("FAILED", attempts.status(id));
        assertThrows(IllegalStateException.class, () -> attempts.execute(id));
        assertEquals(2, ((List<?>) attempts.detail(id).get("audit")).size());
    }

    private String createUncertain(Path root) throws Exception {
        try (var watcher = FileSystems.getDefault().newWatchService()) {
            root.register(watcher, StandardWatchEventKinds.ENTRY_CREATE);
            Process child = start(root, ExperimentCli.class.getName(), "sent", "--mode=mock", "--run-id=run", "--output=" + root, "--groups=B", "--cases=shop-count", "--repeats=1");
            waitReady(watcher, child, "sent.ready");
            child.toHandle().destroyForcibly(); assertTrue(child.waitFor(10, TimeUnit.SECONDS));
        }
        var manifest = new ObjectMapper().readTree(root.resolve("run/manifest.json").toFile());
        return manifest.path("schedule").get(0).path("trialId").asText();
    }

    private Process start(Path root, String main, String hook, String... args) throws Exception {
        var cmd = new ArrayList<String>(); cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        cmd.add("-Ddatapilot.experiment.testHook=" + hook); cmd.add("-Ddatapilot.experiment.testHookDir=" + root);
        cmd.add("-cp"); cmd.add(System.getProperty("java.class.path")); cmd.add(main); cmd.addAll(List.of(args));
        return new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(root.resolve(hook + ".log").toFile()).start();
    }
    private void waitReady(WatchService watcher, Process child, String name) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(50); boolean ready = false;
        while (!ready && System.nanoTime() < deadline && child.isAlive()) {
            var key = watcher.poll(5, TimeUnit.SECONDS); if (key == null) continue;
            for (var event : key.pollEvents()) if (event.context().toString().equals(name)) ready = true;
            key.reset();
        }
        if (!ready) { child.toHandle().destroyForcibly(); fail("Child did not reach " + name); }
    }
    private Map<String, String> originalHashes(Path run) throws Exception {
        Map<String, String> hashes = new TreeMap<>();
        for (String dir : List.of("trials", "snapshots")) {
            Path path = run.resolve(dir); if (!Files.exists(path)) continue;
            try (var files = Files.walk(path)) {
                for (Path file : files.filter(Files::isRegularFile).toList()) hashes.put(run.relativize(file).toString(), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))));
            }
        }
        hashes.put("manifest.json", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(run.resolve("manifest.json")))));
        return hashes;
    }
}
