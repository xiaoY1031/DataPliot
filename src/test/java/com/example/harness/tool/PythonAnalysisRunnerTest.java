package com.example.harness.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class PythonAnalysisRunnerTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void reportsMissingInterpreterConfiguration() {
        PythonAnalysisProperties properties = properties("");
        PythonAnalysisRunner runner = new PythonAnalysisRunner(
                properties,
                objectMapper,
                provider(new FakeBackend("verify-not-configured")));

        PythonAnalysisRunner.PythonRunnerException error = expectFailure(
                runner, "result = {}");

        assertEquals("PYTHON_NOT_CONFIGURED", error.errorCode());
    }

    @Test
    void reportsUnavailableInterpreter() {
        PythonAnalysisProperties properties = properties("missing-python");
        PythonAnalysisRunner runner = new PythonAnalysisRunner(
                properties,
                objectMapper,
                provider(new FakeBackend("verify-unavailable")));

        PythonAnalysisRunner.PythonRunnerException error = expectFailure(
                runner, "result = {}");

        assertEquals("PYTHON_NOT_AVAILABLE", error.errorCode());
    }

    @Test
    void pythonPolicyBlocksPandasDatabaseEntryPoints() throws Exception {
        String script;
        try (var input = PythonAnalysisRunnerTest.class.getClassLoader()
                .getResourceAsStream("python/datapilot_analysis_runner.py")) {
            if (input == null) {
                throw new AssertionError("missing Python analysis runner resource");
            }
            script = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }

        assertTrue(script.contains("\"read_sql\""));
        assertTrue(script.contains("\"read_sql_query\""));
        assertTrue(script.contains("\"read_sql_table\""));
        assertTrue(script.contains("\"to_sql\""));
        assertTrue(script.contains("\"import_optional_dependency\""));
        assertTrue(script.contains("node.value.id == \"pd\""));
    }

    @Test
    void returnsValidatedJsonObjectFromChildProcess() throws Exception {
        PythonAnalysisProperties properties = properties("python");
        FakeBackend backend = new FakeBackend("normal");
        PythonAnalysisRunner runner = new PythonAnalysisRunner(
                properties, objectMapper, provider(backend));

        PythonAnalysisRunner.PythonRunResult run = runner.run(dataset(), "ignored");

        assertEquals(3, run.root().path("result").path("value").asInt());
        assertTrue(run.root().path("warnings").isArray());
        assertTrue(run.pythonProcessMs() >= 0);
        assertEquals(PythonExecutionTrustLevel.AGENT_GENERATED, backend.verifiedTrustLevel);
        assertEquals(PythonExecutionTrustLevel.AGENT_GENERATED, backend.executedTrustLevel);
    }

    @Test
    void rejectsMultipleJsonDocuments() {
        PythonAnalysisProperties properties = properties("python");
        PythonAnalysisRunner runner = runner(properties, "multiple-json");

        PythonAnalysisRunner.PythonRunnerException error = expectFailure(runner, "ignored");

        assertEquals("PYTHON_RESULT_INVALID", error.errorCode());
    }

    @Test
    void rejectsMissingOrNonObjectResult() {
        PythonAnalysisProperties properties = properties("python");

        assertEquals(
                "PYTHON_RESULT_INVALID",
                expectFailure(runner(properties, "missing-result"), "ignored").errorCode());
        assertEquals(
                "PYTHON_RESULT_INVALID",
                expectFailure(runner(properties, "array-result"), "ignored").errorCode());
    }

    @Test
    void classifiesCodePolicyAndDependencyFailures() {
        PythonAnalysisProperties properties = properties("python");

        assertEquals(
                "PYTHON_CODE_REJECTED",
                expectFailure(runner(properties, "code-rejected"), "ignored").errorCode());
        assertEquals(
                "PYTHON_DEPENDENCY_MISSING",
                expectFailure(runner(properties, "dependency-missing"), "ignored").errorCode());
    }

    @Test
    void stopsProcessWhenStdoutOrStderrExceedsLimit() {
        PythonAnalysisProperties stdoutProperties = properties("python");
        stdoutProperties.setMaxOutputBytes(512);
        assertEquals(
                "PYTHON_OUTPUT_TOO_LARGE",
                expectFailure(runner(stdoutProperties, "large-stdout"), "ignored").errorCode());

        PythonAnalysisProperties stderrProperties = properties("python");
        stderrProperties.setMaxStderrBytes(512);
        assertEquals(
                "PYTHON_OUTPUT_TOO_LARGE",
                expectFailure(runner(stderrProperties, "large-stderr"), "ignored").errorCode());
    }

    @Test
    void terminatesTimedOutProcess() {
        PythonAnalysisProperties properties = properties("python");
        properties.setTimeoutSeconds(1);
        PythonAnalysisRunner runner = runner(properties, "timeout");

        PythonAnalysisRunner.PythonRunnerException error = expectFailure(runner, "ignored");

        assertEquals("PYTHON_TIMEOUT", error.errorCode());
    }

    private PythonAnalysisRunner runner(PythonAnalysisProperties properties, String mode) {
        return new PythonAnalysisRunner(
                properties, objectMapper, provider(new FakeBackend(mode)));
    }

    @SuppressWarnings("unchecked")
    private ObjectProvider<PythonExecutionBackend> provider(PythonExecutionBackend backend) {
        ObjectProvider<PythonExecutionBackend> provider =
                org.mockito.Mockito.mock(ObjectProvider.class);
        org.mockito.Mockito.when(provider.orderedStream())
                .thenReturn(java.util.stream.Stream.of(backend));
        return provider;
    }

    private PythonAnalysisRunner.PythonRunnerException expectFailure(
            PythonAnalysisRunner runner, String code) {
        try {
            runner.run(dataset(), code);
            fail("expected PythonRunnerException");
            return null;
        } catch (PythonAnalysisRunner.PythonRunnerException e) {
            return e;
        }
    }

    private PythonAnalysisProperties properties(String executable) {
        PythonAnalysisProperties properties = new PythonAnalysisProperties();
        properties.setExecutable(executable);
        properties.setTimeoutSeconds(5);
        properties.setMaxInputBytes(4096);
        properties.setMaxOutputBytes(4096);
        properties.setMaxStderrBytes(4096);
        return properties;
    }

    private byte[] dataset() {
        return "{\"columns\":[],\"rows\":[],\"rowCount\":0}"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static final class FakeBackend implements PythonExecutionBackend {
        private final String mode;
        private PythonExecutionTrustLevel verifiedTrustLevel;
        private PythonExecutionTrustLevel executedTrustLevel;

        private FakeBackend(String mode) {
            this.mode = mode;
        }

        @Override
        public void verifyAvailable(PythonExecutionTrustLevel trustLevel)
                throws PythonProcessException {
            verifiedTrustLevel = trustLevel;
            if ("verify-not-configured".equals(mode)) {
                throw new PythonProcessException(
                        "PYTHON_NOT_CONFIGURED", "Python 解释器尚未配置。");
            }
            if ("verify-unavailable".equals(mode)) {
                throw new PythonProcessException(
                        "PYTHON_NOT_AVAILABLE", "Python 解释器不可用。");
            }
        }

        @Override
        public PythonProcessResult execute(
                PythonExecutionTrustLevel trustLevel,
                PythonProcessSpec spec,
                byte[] stdinBytes) throws PythonProcessException {
            executedTrustLevel = trustLevel;
            return switch (mode) {
                case "normal" -> result(
                        0, "{\"result\":{\"value\":3},\"warnings\":[]}", "");
                case "multiple-json" -> result(
                        0, "{\"result\":{}} {\"result\":{}}", "");
                case "missing-result" -> result(0, "{\"warnings\":[]}", "");
                case "array-result" -> result(0, "{\"result\":[]}", "");
                case "code-rejected" -> result(
                        1, "", "PYTHON_CODE_REJECTED: import");
                case "dependency-missing" -> result(
                        1, "", "ModuleNotFoundError: No module named scipy");
                case "large-stdout", "large-stderr" -> throw new PythonProcessException(
                        "PYTHON_OUTPUT_TOO_LARGE", "Python 输出超过限制。");
                case "timeout" -> throw new PythonProcessException(
                        "PYTHON_TIMEOUT", "Python 执行超时。");
                default -> throw new IllegalArgumentException(mode);
            };
        }

        @Override
        public boolean supports(PythonExecutionTrustLevel trustLevel) {
            return trustLevel == PythonExecutionTrustLevel.AGENT_GENERATED;
        }

        @Override
        public boolean productionSafe(PythonExecutionTrustLevel trustLevel) {
            return true;
        }

        @Override
        public String backendId() {
            return "test-python-analysis";
        }

        private PythonProcessResult result(int exitCode, String stdout, String stderr) {
            return new PythonProcessResult(
                    exitCode,
                    stdout.getBytes(StandardCharsets.UTF_8),
                    stderr.getBytes(StandardCharsets.UTF_8),
                    Map.of(),
                    7);
        }
    }
}
