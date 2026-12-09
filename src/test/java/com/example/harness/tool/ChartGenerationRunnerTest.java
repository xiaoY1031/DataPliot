package com.example.harness.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChartGenerationRunnerTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void validatesPngAndReturnsDimensions() throws Exception {
        PythonExecutionBackend executionBackend = mock(PythonExecutionBackend.class);
        when(executionBackend.supports(
                PythonExecutionTrustLevel.FIXED_APPLICATION_SCRIPT)).thenReturn(true);
        when(executionBackend.execute(
                eq(PythonExecutionTrustLevel.FIXED_APPLICATION_SCRIPT), any(), any()))
                .thenReturn(new PythonProcessResult(
                0, "{\"warnings\":[]}".getBytes(StandardCharsets.UTF_8), new byte[0],
                Map.of("chart.png", png(120, 72)), 25));
        ChartGenerationRunner runner = new ChartGenerationRunner(
                provider(executionBackend), properties(), objectMapper);

        ChartGenerationRunner.ChartRunResult result = runner.run(
                dataset(), validatedChart());

        assertEquals(120, result.width());
        assertEquals(72, result.height());
        assertEquals(25, result.renderMs());
        verify(executionBackend).verifyAvailable(
                PythonExecutionTrustLevel.FIXED_APPLICATION_SCRIPT);
    }

    @Test
    void rejectsInvalidPngAndClassifiesMissingDependency() throws Exception {
        PythonExecutionBackend invalid = mock(PythonExecutionBackend.class);
        when(invalid.supports(
                PythonExecutionTrustLevel.FIXED_APPLICATION_SCRIPT)).thenReturn(true);
        when(invalid.execute(
                eq(PythonExecutionTrustLevel.FIXED_APPLICATION_SCRIPT), any(), any()))
                .thenReturn(new PythonProcessResult(
                0, "{}".getBytes(StandardCharsets.UTF_8), new byte[0],
                Map.of("chart.png", "not-png".getBytes(StandardCharsets.UTF_8)), 1));
        assertEquals("CHART_OUTPUT_INVALID", failure(new ChartGenerationRunner(
                provider(invalid), properties(), objectMapper)).errorCode());

        PythonExecutionBackend missing = mock(PythonExecutionBackend.class);
        when(missing.supports(
                PythonExecutionTrustLevel.FIXED_APPLICATION_SCRIPT)).thenReturn(true);
        when(missing.execute(
                eq(PythonExecutionTrustLevel.FIXED_APPLICATION_SCRIPT), any(), any()))
                .thenReturn(new PythonProcessResult(
                1, new byte[0], "ModuleNotFoundError: No module named 'matplotlib'"
                        .getBytes(StandardCharsets.UTF_8), Map.of(), 1));
        assertEquals("CHART_DEPENDENCY_MISSING", failure(new ChartGenerationRunner(
                provider(missing), properties(), objectMapper)).errorCode());
    }

    private ChartGenerationRunner.ChartGenerationException failure(ChartGenerationRunner runner) {
        try {
            runner.run(dataset(), validatedChart());
            fail("expected ChartGenerationException");
            return null;
        } catch (ChartGenerationRunner.ChartGenerationException e) {
            return e;
        }
    }

    @SuppressWarnings("unchecked")
    private ObjectProvider<PythonExecutionBackend> provider(PythonExecutionBackend backend) {
        ObjectProvider<PythonExecutionBackend> provider = mock(ObjectProvider.class);
        when(provider.orderedStream()).thenReturn(java.util.stream.Stream.of(backend));
        return provider;
    }

    private ChartGenerationProperties properties() {
        ChartGenerationProperties value = new ChartGenerationProperties();
        value.setMaxImageBytes(100_000);
        return value;
    }

    private ChartDataValidator.ValidatedChart validatedChart() {
        return new ChartDataValidator.ValidatedChart(new ChartDataValidator.ChartSpec(
                "bar", "测试", "name", "value", "", "", "", 20), 1, 0);
    }

    private byte[] dataset() {
        return "{\"columns\":[],\"rows\":[],\"rowCount\":0}"
                .getBytes(StandardCharsets.UTF_8);
    }

    private byte[] png(int width, int height) throws Exception {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(image, "png", output);
        return output.toByteArray();
    }
}
