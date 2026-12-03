package com.example.harness.experiment;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class ProcessCrashRecoveryTest {
    @Test
    void killsIndependentJvmAtFiveStages(@TempDir Path root) throws Exception {
        for (String stage : java.util.List.of("before", "running", "sent", "response", "completed")) {
            Path run = root.resolve(stage); Files.createDirectories(run);
            Process child = start(run, stage);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!Files.exists(run.resolve(stage + ".ready")) && child.isAlive() && System.nanoTime() < deadline) Thread.sleep(25);
            assertTrue(Files.exists(run.resolve(stage + ".ready")), "child did not reach " + stage);
            child.toHandle().destroyForcibly();
            assertTrue(child.waitFor(10, TimeUnit.SECONDS));
            var store = new ExperimentResultStore(run, new ObjectMapper());
            assertTrue(store.verifyChecked(run.resolve("manifest.json")));
            var expected = stage.equals("before") ? ExperimentResultStore.State.NOT_STARTED :
                    stage.equals("completed") ? ExperimentResultStore.State.COMPLETED : ExperimentResultStore.State.UNCERTAIN;
            assertEquals(expected, store.state("trial-1"), stage);
            if (stage.equals("sent") || stage.equals("response") || stage.equals("completed")) assertTrue(store.verifyChecked(run.resolve("snapshots/trial-1/llm-1-request.json")));
            if (stage.equals("response") || stage.equals("completed")) assertTrue(store.verifyChecked(run.resolve("snapshots/trial-1/llm-1-response.json")));
            Process restarted = start(run, "resume");
            assertTrue(restarted.waitFor(30, TimeUnit.SECONDS));
            assertEquals(expected == ExperimentResultStore.State.UNCERTAIN ? 1 : 0, restarted.exitValue(), stage);
            assertEquals(expected == ExperimentResultStore.State.UNCERTAIN ? expected : ExperimentResultStore.State.COMPLETED, store.state("trial-1"));
        }
    }
    private Process start(Path run, String stage) throws Exception {
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", System.getProperty("java.class.path"), CrashWorker.class.getName(), run.toString(), stage)
                .redirectErrorStream(true).redirectOutput(run.resolve(stage + ".log").toFile()).start();
    }
}
