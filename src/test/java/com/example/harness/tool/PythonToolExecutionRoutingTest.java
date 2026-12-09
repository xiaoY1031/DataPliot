package com.example.harness.tool;

import com.example.harness.security.SecurityContext;
import com.example.harness.security.gateway.AnalysisDataset;
import com.example.harness.security.gateway.GatewayResult;
import com.example.harness.security.gateway.SecurityGateway;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static com.example.harness.security.SecurityTestSupport.context;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PythonToolExecutionRoutingTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void pythonToolQueriesGatewayBeforeUsingAgentGeneratedBackend() throws Exception {
        List<String> events = new ArrayList<>();
        RecordingBackend backend = new RecordingBackend(events);
        SecurityGateway gateway = gateway(events, pythonDataset());
        PythonAnalysisProperties properties = new PythonAnalysisProperties();
        PythonAnalysisRunner runner = new PythonAnalysisRunner(
                properties, objectMapper, provider(backend));
        RunPythonAnalysisTool tool = new RunPythonAnalysisTool(
                gateway, runner, properties, objectMapper);

        ToolResult result = tool.execute(
                context("run_python_analysis"),
                new ToolInvocation(
                        "route-python",
                        "run_python_analysis",
                        objectMapper.createObjectNode()
                                .put("sql", "SELECT amount FROM orders")
                                .put("code", "result = {'total': 12}")));

        assertTrue(result.success(), result.toString());
        assertEquals(List.of("gateway", "backend"), events);
        assertEquals(PythonExecutionTrustLevel.AGENT_GENERATED, backend.executedTrustLevel);
        assertEquals(12, objectMapper.readTree(result.content())
                .path("result").path("total").asInt());
    }

    @Test
    void chartToolQueriesGatewayBeforeUsingFixedScriptBackend() throws Exception {
        List<String> events = new ArrayList<>();
        RecordingBackend backend = new RecordingBackend(events);
        SecurityGateway gateway = gateway(events, chartDataset());
        ChartGenerationProperties properties = new ChartGenerationProperties();
        ChartGenerationRunner runner = new ChartGenerationRunner(
                provider(backend), properties, objectMapper);
        ChartArtifactStore artifactStore = mock(ChartArtifactStore.class);
        Instant now = Instant.now();
        when(artifactStore.save(any(), any(), anyInt(), anyInt())).thenReturn(
                new ChartArtifactStore.ChartArtifact(
                        "123e4567-e89b-12d3-a456-426614174000",
                        "development-local", "test-task", "route-chart",
                        2, 2, backend.png.length, now, now.plusSeconds(3600)));
        GenerateChartTool tool = new GenerateChartTool(
                gateway,
                new ChartDataValidator(objectMapper, properties),
                runner,
                artifactStore,
                objectMapper);
        SecurityContext context = new SecurityContext(
                com.example.harness.security.SecurityTestSupport.principal(),
                "generate_chart", "default", "test-task", "route-chart");

        ToolResult result = tool.execute(
                context,
                new ToolInvocation(
                        "route-chart",
                        "generate_chart",
                        objectMapper.createObjectNode()
                                .put("sql", "SELECT category, amount FROM totals")
                                .put("chart_type", "bar")
                                .put("title", "Totals")
                                .put("x", "category")
                                .put("y", "amount")));

        assertTrue(result.success(), result.toString());
        assertEquals(List.of("gateway", "backend"), events);
        assertEquals(
                PythonExecutionTrustLevel.FIXED_APPLICATION_SCRIPT,
                backend.executedTrustLevel);
        assertEquals("chart", objectMapper.readTree(result.content())
                .path("artifact").path("type").asText());
    }

    @Test
    void backendFailureReturnsStableToolErrorAfterGatewayQuery() throws Exception {
        List<String> events = new ArrayList<>();
        RecordingBackend backend = new RecordingBackend(events);
        backend.failure = new PythonProcessException(
                "PYTHON_EXECUTION_BACKEND_FAILED", "safe backend unavailable");
        PythonAnalysisProperties properties = new PythonAnalysisProperties();
        RunPythonAnalysisTool tool = new RunPythonAnalysisTool(
                gateway(events, pythonDataset()),
                new PythonAnalysisRunner(properties, objectMapper, provider(backend)),
                properties,
                objectMapper);

        ToolResult result = tool.execute(
                context("run_python_analysis"),
                new ToolInvocation(
                        "route-failure",
                        "run_python_analysis",
                        objectMapper.createObjectNode()
                                .put("sql", "SELECT amount FROM orders")
                                .put("code", "result = {}")));

        assertEquals("PYTHON_EXECUTION_BACKEND_FAILED", result.errorCode());
        assertEquals(List.of("gateway", "backend"), events);
    }

    private SecurityGateway gateway(List<String> events, byte[] dataset) {
        SecurityGateway gateway = mock(SecurityGateway.class);
        when(gateway.executeAnalysisSql(any(), any())).thenAnswer(invocation -> {
            events.add("gateway");
            return GatewayResult.success(new AnalysisDataset(dataset, 1, 3));
        });
        return gateway;
    }

    @SuppressWarnings("unchecked")
    private ObjectProvider<PythonExecutionBackend> provider(PythonExecutionBackend backend) {
        ObjectProvider<PythonExecutionBackend> provider = mock(ObjectProvider.class);
        when(provider.orderedStream()).thenAnswer(invocation -> Stream.of(backend));
        return provider;
    }

    private byte[] pythonDataset() {
        return ("{\"columns\":[{\"name\":\"amount\",\"jdbcType\":3}],"
                + "\"rows\":[{\"amount\":12}],\"rowCount\":1}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private byte[] chartDataset() {
        return ("{\"columns\":["
                + "{\"name\":\"category\",\"jdbcType\":12},"
                + "{\"name\":\"amount\",\"jdbcType\":3}],"
                + "\"rows\":[{\"category\":\"A\",\"amount\":12}],"
                + "\"rowCount\":1}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private byte[] png() throws Exception {
        BufferedImage image = new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(image, "png", output);
        return output.toByteArray();
    }

    private final class RecordingBackend implements PythonExecutionBackend {
        private final List<String> events;
        private final byte[] png;
        private PythonExecutionTrustLevel executedTrustLevel;
        private PythonProcessException failure;

        private RecordingBackend(List<String> events) throws Exception {
            this.events = events;
            this.png = png();
        }

        @Override
        public void verifyAvailable(PythonExecutionTrustLevel trustLevel) {
        }

        @Override
        public PythonProcessResult execute(
                PythonExecutionTrustLevel trustLevel,
                PythonProcessSpec spec,
                byte[] stdinBytes) throws PythonProcessException {
            events.add("backend");
            executedTrustLevel = trustLevel;
            if (failure != null) {
                throw failure;
            }
            if (trustLevel == PythonExecutionTrustLevel.AGENT_GENERATED) {
                return new PythonProcessResult(
                        0,
                        "{\"result\":{\"total\":12},\"warnings\":[]}"
                                .getBytes(StandardCharsets.UTF_8),
                        new byte[0],
                        Map.of(),
                        5);
            }
            return new PythonProcessResult(
                    0,
                    "{\"warnings\":[]}".getBytes(StandardCharsets.UTF_8),
                    new byte[0],
                    Map.of("chart.png", png),
                    7);
        }

        @Override
        public boolean supports(PythonExecutionTrustLevel trustLevel) {
            return trustLevel != null;
        }

        @Override
        public boolean productionSafe(PythonExecutionTrustLevel trustLevel) {
            return true;
        }

        @Override
        public String backendId() {
            return "recording-test-backend";
        }
    }
}
