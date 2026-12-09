package com.example.harness.tool;

import com.example.harness.HarnessApplication;
import com.example.harness.security.SecurityTestSupport;
import com.example.harness.security.gateway.SecurityGateway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class PythonExecutionSecurityTest {

    @Test
    void defaultConfigurationDoesNotRegisterToolsAndForgedCallsFailClosed() {
        try (ConfigurableApplicationContext context = start(
                null,
                new Class<?>[]{DisabledToolProbeConfiguration.class})) {
            ToolRegistry registry = context.getBean(ToolRegistry.class);
            assertTrue(registry.find("run_python_analysis").isEmpty());
            assertTrue(registry.find("generate_chart").isEmpty());
            assertTrue(context.getBeansOfType(RunPythonAnalysisTool.class).isEmpty());
            assertTrue(context.getBeansOfType(GenerateChartTool.class).isEmpty());
            assertTrue(context.getBeansOfType(PythonAnalysisRunner.class).isEmpty());
            assertTrue(context.getBeansOfType(ChartGenerationRunner.class).isEmpty());

            ToolExecutor executor = context.getBean(ToolExecutor.class);
            ToolResult python = executor.execute(
                    SecurityTestSupport.context("run_python_analysis"),
                    "forged-python",
                    "run_python_analysis",
                    "{\"sql\":\"SELECT 1\",\"code\":\"result = {}\"}");
            ToolResult chart = executor.execute(
                    SecurityTestSupport.context("generate_chart"),
                    "forged-chart",
                    "generate_chart",
                    "{\"sql\":\"SELECT 1\",\"chart_type\":\"bar\",\"title\":\"x\"}");

            assertEquals("SECURITY_TOOL_UNKNOWN", python.errorCode());
            assertEquals("SECURITY_TOOL_UNKNOWN", chart.errorCode());
            verifyNoInteractions(context.getBean(
                    "disabledToolSecurityGateway", SecurityGateway.class));
            verifyNoInteractions(context.getBean(
                    "disabledToolExecutionBackend", PythonExecutionBackend.class));
        }
    }

    @Test
    void developmentRegistersLocalBackendAndBothToolsWhenEnabled() {
        try (ConfigurableApplicationContext context = start(
                "development",
                new Class<?>[0],
                "--datapilot.python.enabled=true",
                "--datapilot.chart.enabled=true")) {
            assertInstanceOf(
                    LocalProcessPythonExecutionBackend.class,
                    context.getBean(PythonExecutionBackend.class));
            assertInstanceOf(
                    RunPythonAnalysisTool.class,
                    context.getBean(ToolRegistry.class)
                            .find("run_python_analysis").orElseThrow());
            assertInstanceOf(
                    GenerateChartTool.class,
                    context.getBean(ToolRegistry.class)
                            .find("generate_chart").orElseThrow());
        }
    }

    @Test
    void productionWithFeaturesDisabledStartsWithoutPythonBackend() {
        try (ConfigurableApplicationContext context = start(
                "production",
                new Class<?>[]{TrustedIdentityConfiguration.class})) {
            assertTrue(context.getBeansOfType(PythonExecutionBackend.class).isEmpty());
            assertTrue(context.getBeansOfType(PythonAnalysisRunner.class).isEmpty());
            assertTrue(context.getBeansOfType(ChartGenerationRunner.class).isEmpty());
            assertTrue(context.getBeansOfType(RunPythonAnalysisTool.class).isEmpty());
            assertTrue(context.getBeansOfType(GenerateChartTool.class).isEmpty());
            assertTrue(context.getBean(ToolRegistry.class)
                    .find("run_python_analysis").isEmpty());
            assertTrue(context.getBean(ToolRegistry.class)
                    .find("generate_chart").isEmpty());
        }
    }

    @Test
    void productionNeverRegistersLocalBackend() {
        try (ConfigurableApplicationContext context = start(
                "production",
                new Class<?>[]{TrustedIdentityConfiguration.class})) {
            assertTrue(context.getBeansOfType(LocalProcessPythonExecutionBackend.class).isEmpty());
            assertFalse(context.containsBean("localProcessPythonExecutionBackend"));
        }
    }

    @Test
    void productionPythonFeatureRequiresSafeBackendAtStartup() {
        RuntimeException error = assertThrows(RuntimeException.class, () -> start(
                "production",
                new Class<?>[]{TrustedIdentityConfiguration.class},
                "--datapilot.python.enabled=true"));

        assertTrue(messageChain(error).contains(
                ProductionPythonExecutionPolicy.PYTHON_BACKEND_REQUIRED_MESSAGE));
    }

    @Test
    void productionChartFeatureRequiresSafeBackendAtStartup() {
        RuntimeException error = assertThrows(RuntimeException.class, () -> start(
                "production",
                new Class<?>[]{TrustedIdentityConfiguration.class},
                "--datapilot.chart.enabled=true"));

        assertTrue(messageChain(error).contains(
                ProductionPythonExecutionPolicy.CHART_BACKEND_REQUIRED_MESSAGE));
    }

    @Test
    void productionRejectsAnUnsafeBackendEvenWhenFeaturesAreDisabled() {
        RuntimeException error = assertThrows(RuntimeException.class, () -> start(
                "production",
                new Class<?>[]{TrustedIdentityConfiguration.class, UnsafeBackendConfiguration.class}));

        assertTrue(messageChain(error).contains(
                ProductionPythonExecutionPolicy.UNSAFE_BACKEND_MESSAGE));
    }

    @Test
    void productionAcceptsAnExplicitlySafeBackendForEnabledPythonFeature() {
        try (ConfigurableApplicationContext context = start(
                "production",
                new Class<?>[]{TrustedIdentityConfiguration.class, SafeBackendConfiguration.class},
                "--datapilot.python.enabled=true")) {
            assertEquals(1, context.getBeansOfType(PythonExecutionBackend.class).size());
            assertTrue(context.getBeansOfType(LocalProcessPythonExecutionBackend.class).isEmpty());
            assertTrue(context.getBeansOfType(PythonAnalysisRunner.class).containsKey("pythonAnalysisRunner"));
            assertTrue(context.getBeansOfType(RunPythonAnalysisTool.class).containsKey("runPythonAnalysisTool"));
        }
    }

    @Test
    void productionAllowsSeparateSafeBackendsForAgentAndFixedScripts() throws Exception {
        try (ConfigurableApplicationContext context = start(
                "production",
                new Class<?>[]{
                        TrustedIdentityConfiguration.class,
                        SplitSafeBackendConfiguration.class},
                "--datapilot.python.enabled=true",
                "--datapilot.chart.enabled=true")) {
            assertEquals(2, context.getBeansOfType(PythonExecutionBackend.class).size());
            context.getBean(PythonAnalysisRunner.class).verifyAvailable();
            context.getBean(ChartGenerationRunner.class).verifyAvailable();
        }
    }

    private ConfigurableApplicationContext start(
            String profile,
            Class<?>[] additionalSources,
            String... args) {
        SpringApplicationBuilder builder = new SpringApplicationBuilder(HarnessApplication.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "spring.main.banner-mode=off",
                        "spring.main.register-shutdown-hook=false",
                        "logging.level.root=ERROR");
        if (profile != null) {
            builder.profiles(profile);
        }
        if (additionalSources.length > 0) {
            builder.sources(additionalSources);
        }
        List<String> launchArguments = new ArrayList<>(List.of(args));
        launchArguments.add("--datapilot.chart.output-directory="
                + Path.of("target", "python-execution-security-artifacts")
                        .toAbsolutePath().normalize());
        return builder.run(launchArguments.toArray(String[]::new));
    }

    private String messageChain(Throwable error) {
        StringBuilder messages = new StringBuilder();
        Throwable current = error;
        while (current != null) {
            if (current.getMessage() != null) {
                messages.append(current.getMessage()).append('\n');
            }
            current = current.getCause();
        }
        return messages.toString();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class DisabledToolProbeConfiguration {
        @Bean
        @Primary
        SecurityGateway disabledToolSecurityGateway() {
            return mock(SecurityGateway.class);
        }

        @Bean
        PythonExecutionBackend disabledToolExecutionBackend() {
            return mock(PythonExecutionBackend.class);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TrustedIdentityConfiguration {
        @Bean
        com.example.harness.security.TrustedPrincipalSource trustedPrincipalSource() {
            return () -> "authenticated-user";
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class UnsafeBackendConfiguration {
        @Bean
        PythonExecutionBackend unsafePythonExecutionBackend() {
            return backend(false);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class SafeBackendConfiguration {
        @Bean
        PythonExecutionBackend safePythonExecutionBackend() {
            return backend(true);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class SplitSafeBackendConfiguration {
        @Bean
        PythonExecutionBackend agentPythonExecutionBackend() {
            return backend(true, PythonExecutionTrustLevel.AGENT_GENERATED);
        }

        @Bean
        PythonExecutionBackend chartPythonExecutionBackend() {
            return backend(true, PythonExecutionTrustLevel.FIXED_APPLICATION_SCRIPT);
        }
    }

    private static PythonExecutionBackend backend(boolean productionSafe) {
        return backend(productionSafe, PythonExecutionTrustLevel.values());
    }

    private static PythonExecutionBackend backend(
            boolean productionSafe,
            PythonExecutionTrustLevel... supportedTrustLevels) {
        Set<PythonExecutionTrustLevel> supported = Set.of(supportedTrustLevels);
        return new PythonExecutionBackend() {
            @Override
            public void verifyAvailable(PythonExecutionTrustLevel trustLevel) {
            }

            @Override
            public PythonProcessResult execute(
                    PythonExecutionTrustLevel trustLevel,
                    PythonProcessSpec spec,
                    byte[] stdinBytes) {
                return new PythonProcessResult(0, new byte[0], new byte[0], null, 0);
            }

            @Override
            public boolean supports(PythonExecutionTrustLevel trustLevel) {
                return supported.contains(trustLevel);
            }

            @Override
            public boolean productionSafe(PythonExecutionTrustLevel trustLevel) {
                return productionSafe;
            }

            @Override
            public String backendId() {
                return productionSafe ? "test-safe" : "test-unsafe";
            }
        };
    }
}
