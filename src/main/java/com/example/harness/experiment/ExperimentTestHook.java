package com.example.harness.experiment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/** Disabled unless explicitly enabled in a mock-only child JVM. */
final class ExperimentTestHook {
    static void fail(String point) {
        if (point.equals(System.getProperty("datapilot.experiment.testHook"))) throw new IllegalStateException("Injected mock failure");
    }
    static void pause(String point) {
        if (!point.equals(System.getProperty("datapilot.experiment.testHook"))) return;
        String dir = System.getProperty("datapilot.experiment.testHookDir");
        if (dir == null) throw new IllegalStateException("Test hook directory required");
        try {
            Files.writeString(Path.of(dir).resolve(point + ".ready"), "ready", java.nio.file.StandardOpenOption.CREATE_NEW);
            new CountDownLatch(1).await();
        } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
    }
}
