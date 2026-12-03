package com.example.harness.experiment;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class ExperimentCliCrashTest {
    @Test
    void abandonedTrialIsExcludedFromCompletedAndReported(@TempDir Path root) throws Exception {
        try (var watcher = FileSystems.getDefault().newWatchService()) {
            root.register(watcher, StandardWatchEventKinds.ENTRY_CREATE);
            Process child = start(root, "running");
            boolean ready = false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(50);
            while (!ready && System.nanoTime() < deadline && child.isAlive()) {
                var key = watcher.poll(5, TimeUnit.SECONDS); if (key == null) continue;
                for (var event : key.pollEvents()) if (event.context().toString().equals("running.ready")) ready = true;
                key.reset();
            }
            if (!ready) { child.toHandle().destroyForcibly(); fail("CLI did not reach running"); }
            child.toHandle().destroyForcibly(); assertTrue(child.waitFor(10, TimeUnit.SECONDS));
        }
        Path run = root.resolve("run"); var mapper = new ObjectMapper();
        String id = mapper.readTree(run.resolve("manifest.json").toFile()).path("schedule").get(0).path("trialId").asText();
        new UncertainTrialManager(run, mapper).decide(id, "ABANDON", "synthetic test", false);
        Process resumed = start(root, null); assertTrue(resumed.waitFor(45, TimeUnit.SECONDS)); assertEquals(0, resumed.exitValue());
        assertEquals(ExperimentResultStore.State.UNCERTAIN, new ExperimentResultStore(run, mapper).state(id));
        assertFalse(Files.exists(run.resolve("trials").resolve(id + ".json")));
        assertTrue(Files.readString(run.resolve("report.md")).contains("Abandoned Trials"));
    }
    @Test
    void killsActualCliAtEachBoundary(@TempDir Path root) throws Exception {
        for (String point : java.util.List.of("before", "running", "sent", "response", "skill-loaded", "completed")) {
            Path work = root.resolve(point); Files.createDirectories(work);
            try (var watcher = FileSystems.getDefault().newWatchService()) {
                work.register(watcher, StandardWatchEventKinds.ENTRY_CREATE);
                Process child = start(work, point);
                boolean ready = false;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(50);
                while (!ready && System.nanoTime() < deadline && child.isAlive()) {
                    var key = watcher.poll(5, TimeUnit.SECONDS);
                    if (key == null) continue;
                    for (var event : key.pollEvents()) if (event.context().toString().equals(point + ".ready")) ready = true;
                    key.reset();
                }
                if (!ready) { child.toHandle().destroyForcibly(); fail("CLI did not reach " + point); }
                child.toHandle().destroyForcibly(); assertTrue(child.waitFor(10, TimeUnit.SECONDS));
            }
            Path run = work.resolve("run"); var mapper = new ObjectMapper();
            var store = new ExperimentResultStore(run, mapper);
            assertTrue(store.verifyChecked(run.resolve("manifest.json")));
            var manifest = mapper.readTree(run.resolve("manifest.json").toFile());
            String id = manifest.path("schedule").get(0).path("trialId").asText();
            var state = point.equals("before") ? ExperimentResultStore.State.NOT_STARTED : point.equals("completed") ? ExperimentResultStore.State.COMPLETED : ExperimentResultStore.State.UNCERTAIN;
            assertEquals(state, store.state(id), point);
            if (java.util.List.of("sent", "response", "skill-loaded", "completed").contains(point)) assertTrue(store.verifyChecked(run.resolve("snapshots").resolve(id).resolve("llm-1-request.json")));
            if (java.util.List.of("response", "skill-loaded", "completed").contains(point)) assertTrue(store.verifyChecked(run.resolve("snapshots").resolve(id).resolve("llm-1-response.json")));
            int eventsBefore = store.readSkillEvents(id).size();
            if (point.equals("skill-loaded")) assertTrue(store.readSkillEvents(id).stream().anyMatch(e -> e.path("event").path("eventType").asText().equals("LOADED")));
            Path request = run.resolve("snapshots").resolve(id).resolve("llm-1-request.json");
            Path response = run.resolve("snapshots").resolve(id).resolve("llm-1-response.json");
            byte[] priorRequest = Files.exists(request) ? Files.readAllBytes(request) : null;
            byte[] priorResponse = Files.exists(response) ? Files.readAllBytes(response) : null;
            Process resume = start(work, null); assertTrue(resume.waitFor(45, TimeUnit.SECONDS));
            assertEquals(state == ExperimentResultStore.State.UNCERTAIN ? 1 : 0, resume.exitValue(), point);
            if (state == ExperimentResultStore.State.UNCERTAIN) assertEquals(eventsBefore, store.readSkillEvents(id).size());
            else assertEquals(ExperimentResultStore.State.COMPLETED, store.state(id));
            if (priorRequest != null) assertArrayEquals(priorRequest, Files.readAllBytes(request));
            if (priorResponse != null) assertArrayEquals(priorResponse, Files.readAllBytes(response));
        }
    }
    private Process start(Path output, String point) throws Exception {
        var command = new java.util.ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        if (point != null) { command.add("-Ddatapilot.experiment.testHook=" + point); command.add("-Ddatapilot.experiment.testHookDir=" + output); }
        command.add("-cp"); command.add(System.getProperty("java.class.path")); command.add(ExperimentCli.class.getName());
        command.add("--mode=mock"); command.add("--run-id=run"); command.add("--output=" + output);
        command.add("--groups=B"); command.add("--cases=shop-count"); command.add("--repeats=1");
        return new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.resolve(point == null ? "resume.log" : "child.log").toFile()).start();
    }
}
