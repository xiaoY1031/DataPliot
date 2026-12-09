package com.example.harness.tool;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class PythonProcessRunnerTest {

    @Test
    void startsPythonInIsolatedUtf8Mode() {
        String executable = Path.of("python").toString();
        PythonProcessRunner runner = new PythonProcessRunner(properties(executable));
        Path script = Path.of("runner.py");

        assertEquals(
                List.of(executable, "-I", "-X", "utf8", script.toString()),
                runner.processCommand(script));
    }

    @Test
    void usesEnvironmentAllowlistAndDropsSecrets() {
        PythonProcessRunner runner = new PythonProcessRunner(properties(javaExecutable().toString()));
        Map<String, String> environment = new HashMap<>();
        environment.put("PATH", "safe");
        environment.put("DATAPILOT_DB_PASSWORD", "secret");
        environment.put("LLM_API_KEY", "secret");
        Path temporary = Path.of("target", "python-process-env").toAbsolutePath();

        runner.configureEnvironment(environment, temporary);

        assertEquals("safe", environment.get("PATH"));
        assertEquals(temporary.toString(), environment.get("TEMP"));
        assertEquals(temporary.resolve("matplotlib").toString(), environment.get("MPLCONFIGDIR"));
        assertFalse(environment.containsKey("DATAPILOT_DB_PASSWORD"));
        assertFalse(environment.containsKey("LLM_API_KEY"));
    }

    @Test
    void readsOutputsAndCleansProcessAndTemporaryDirectoryOnSuccess() throws Exception {
        TrackingRunner runner = fakeRunner("normal");
        PythonProcessSpec spec = spec(5, 4096, 4096, Map.of("chart.png", 4096));

        PythonProcessResult result = runner.execute(spec, "request".getBytes(StandardCharsets.UTF_8));

        assertEquals(0, result.exitCode());
        assertEquals("stdout", new String(result.stdout(), StandardCharsets.UTF_8));
        assertTrue(new String(result.stderr(), StandardCharsets.UTF_8).endsWith("stderr"));
        assertArrayEquals("png".getBytes(StandardCharsets.UTF_8), result.outputFiles().get("chart.png"));
        assertProcessAndDirectoryCleaned(runner);
    }

    @Test
    void cleansProcessAndTemporaryDirectoryAfterNonZeroExit() throws Exception {
        TrackingRunner runner = fakeRunner("nonzero");

        PythonProcessResult result = runner.execute(spec(5, 4096, 4096, Map.of()), new byte[0]);

        assertEquals(7, result.exitCode());
        assertProcessAndDirectoryCleaned(runner);
    }

    @Test
    void terminatesTimedOutProcessAndCleansTemporaryDirectory() {
        TrackingRunner runner = fakeRunner("timeout");

        assertEquals("PYTHON_TIMEOUT", failure(
                runner, spec(1, 4096, 4096, Map.of())).errorCode());

        assertProcessAndDirectoryCleaned(runner);
    }

    @Test
    void terminatesKnownChildProcessAfterTimeout() throws Exception {
        Files.createDirectories(Path.of("target"));
        Path marker = Files.createTempFile(Path.of("target"), "python-child-pid-", ".txt")
                .toAbsolutePath();
        Files.deleteIfExists(marker);
        TrackingRunner runner = fakeRunner("child-timeout", marker.toString());
        try {
            assertEquals("PYTHON_TIMEOUT", failure(
                    runner, spec(2, 4096, 4096, Map.of())).errorCode());
            assertTrue(Files.isRegularFile(marker), "child PID marker was not created");
            long childPid = Long.parseLong(Files.readString(marker).trim());
            assertTrue(awaitProcessDeath(childPid, Duration.ofSeconds(5)),
                    "known child process remained alive after timeout");
            assertProcessAndDirectoryCleaned(runner);
        } finally {
            Files.deleteIfExists(marker);
        }
    }

    @Test
    void enforcesOutputLimitsAndStillCleansResources() {
        TrackingRunner stdoutRunner = fakeRunner("large-stdout");
        assertEquals("PYTHON_OUTPUT_TOO_LARGE", failure(
                stdoutRunner, spec(5, 128, 4096, Map.of())).errorCode());
        assertProcessAndDirectoryCleaned(stdoutRunner);

        TrackingRunner fileRunner = fakeRunner("large-file");
        assertEquals("PYTHON_OUTPUT_TOO_LARGE", failure(
                fileRunner, spec(5, 4096, 4096, Map.of("chart.png", 128))).errorCode());
        assertProcessAndDirectoryCleaned(fileRunner);
    }

    @Test
    void cleanupFailureIsWarnedWithoutLeakingPathOrOverridingResult() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(PythonProcessRunner.class);
        Level originalLevel = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.WARN);
        TrackingRunner runner = fakeRunner("normal");
        runner.failCleanup = true;
        try {
            PythonProcessResult result = runner.execute(
                    spec(5, 4096, 4096, Map.of("chart.png", 4096)), new byte[0]);

            assertEquals(0, result.exitCode(), "cleanup failure must not replace execution result");
            ILoggingEvent warning = appender.list.stream()
                    .filter(event -> event.getLevel() == Level.WARN)
                    .filter(event -> event.getFormattedMessage().contains("临时目录清理未完全成功"))
                    .findFirst()
                    .orElseThrow();
            assertFalse(warning.getFormattedMessage().contains(runner.temporaryDirectory.toString()));
            assertFalse(runner.process.isAlive());
        } finally {
            logger.setLevel(originalLevel);
            logger.detachAppender(appender);
            deleteTestDirectory(runner.temporaryDirectory);
        }
    }

    private TrackingRunner fakeRunner(String mode, String... processArguments) {
        return new TrackingRunner(
                properties(javaExecutable().toString()), mode, List.of(processArguments));
    }

    private PythonProcessSpec spec(
            int timeout, int stdout, int stderr, Map<String, Integer> files) {
        return new PythonProcessSpec(
                "python/datapilot_analysis_runner.py", "runner.py",
                "datapilot-process-test-", timeout, 4096, stdout, stderr, files);
    }

    private PythonProcessException failure(PythonProcessRunner runner, PythonProcessSpec spec) {
        try {
            runner.execute(spec, new byte[0]);
            fail("expected PythonProcessException");
            return null;
        } catch (PythonProcessException e) {
            return e;
        }
    }

    private void assertProcessAndDirectoryCleaned(TrackingRunner runner) {
        assertNotNull(runner.process);
        assertFalse(runner.process.isAlive(), "Python process must not remain alive");
        assertNotNull(runner.temporaryDirectory);
        assertFalse(Files.exists(runner.temporaryDirectory), "temporary directory must be removed");
    }

    private boolean awaitProcessDeath(long pid, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                Thread.sleep(50);
            } else {
                return true;
            }
        }
        return !ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    private void deleteTestDirectory(Path directory) throws IOException {
        if (directory == null || !Files.exists(directory)) {
            return;
        }
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private PythonAnalysisProperties properties(String executable) {
        PythonAnalysisProperties properties = new PythonAnalysisProperties();
        properties.setExecutable(executable);
        return properties;
    }

    private Path javaExecutable() {
        String name = System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", name);
    }

    private String absoluteClasspath() {
        String separator = System.getProperty("path.separator");
        return java.util.Arrays.stream(System.getProperty("java.class.path").split(
                        java.util.regex.Pattern.quote(separator)))
                .map(Path::of).map(path -> path.toAbsolutePath().normalize().toString())
                .collect(java.util.stream.Collectors.joining(separator));
    }

    private final class TrackingRunner extends PythonProcessRunner {
        private final String mode;
        private final List<String> processArguments;
        private Path temporaryDirectory;
        private Process process;
        private boolean failCleanup;

        private TrackingRunner(
                PythonAnalysisProperties properties,
                String mode,
                List<String> processArguments) {
            super(properties);
            this.mode = mode;
            this.processArguments = processArguments;
        }

        @Override
        protected Path createTemporaryDirectory(String prefix) throws IOException {
            temporaryDirectory = super.createTemporaryDirectory(prefix);
            return temporaryDirectory;
        }

        @Override
        protected Process startProcess(Path runnerScript, Path temporaryDirectory)
                throws IOException {
            List<String> command = new ArrayList<>();
            command.add(javaExecutable().toString());
            command.add("-cp");
            command.add(absoluteClasspath());
            command.add(FakeProcess.class.getName());
            command.add(mode);
            command.addAll(processArguments);
            process = new ProcessBuilder(command)
                    .directory(temporaryDirectory.toFile())
                    .start();
            return process;
        }

        @Override
        protected void deletePath(Path path) throws IOException {
            if (failCleanup) {
                throw new IOException("synthetic cleanup failure");
            }
            super.deletePath(path);
        }
    }

    public static class FakeProcess {
        public static void main(String[] args) throws Exception {
            System.in.readAllBytes();
            switch (args[0]) {
                case "normal" -> {
                    java.nio.file.Files.writeString(Path.of("chart.png"), "png");
                    System.out.print("stdout");
                    System.err.print("stderr");
                }
                case "nonzero" -> {
                    System.err.print("failed");
                    System.exit(7);
                }
                case "large-stdout" -> System.out.print("x".repeat(32_000));
                case "large-file" -> java.nio.file.Files.writeString(Path.of("chart.png"), "x".repeat(32_000));
                case "timeout" -> Thread.sleep(10_000);
                case "child-timeout" -> {
                    Process child = new ProcessBuilder(
                            javaExecutableForChild().toString(),
                            "-cp", System.getProperty("java.class.path"),
                            ChildSleeper.class.getName())
                            .start();
                    Files.writeString(Path.of(args[1]), Long.toString(child.pid()));
                    Thread.sleep(10_000);
                }
                default -> throw new IllegalArgumentException(args[0]);
            }
        }

        private static Path javaExecutableForChild() {
            String name = System.getProperty("os.name").toLowerCase().contains("win")
                    ? "java.exe" : "java";
            return Path.of(System.getProperty("java.home"), "bin", name);
        }
    }

    public static class ChildSleeper {
        public static void main(String[] args) throws Exception {
            Thread.sleep(30_000);
        }
    }
}
