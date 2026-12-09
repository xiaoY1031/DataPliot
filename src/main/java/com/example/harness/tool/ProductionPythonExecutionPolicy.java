package com.example.harness.tool;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.List;

/** Production 启动保护：功能开启时必须存在唯一且明确声明为生产安全的执行后端。 */
@Component
@Profile("production")
public final class ProductionPythonExecutionPolicy implements SmartInitializingSingleton {

    static final String UNSAFE_BACKEND_MESSAGE =
            "Production 禁止注册本地或其他非沙箱 Python 执行后端";
    static final String PYTHON_BACKEND_REQUIRED_MESSAGE =
            "Production 已启用 run_python_analysis，但尚未配置生产安全的 Python 执行后端";
    static final String CHART_BACKEND_REQUIRED_MESSAGE =
            "Production 已启用 generate_chart，但尚未配置生产安全的 Python 执行后端";
    static final String BACKEND_AMBIGUOUS_MESSAGE =
            "Production 必须为启用的 Python 功能配置唯一的生产安全执行后端";

    private final PythonAnalysisProperties pythonProperties;
    private final ChartGenerationProperties chartProperties;
    private final List<PythonExecutionBackend> backends;

    public ProductionPythonExecutionPolicy(
            PythonAnalysisProperties pythonProperties,
            ChartGenerationProperties chartProperties,
            List<PythonExecutionBackend> backends) {
        this.pythonProperties = pythonProperties;
        this.chartProperties = chartProperties;
        this.backends = List.copyOf(backends);
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (backends.stream().anyMatch(this::unsafeForAnySupportedTrustLevel)) {
            throw new IllegalStateException(UNSAFE_BACKEND_MESSAGE);
        }
        if (pythonProperties.isEnabled()) {
            requireUniqueSafeBackend(
                    PythonExecutionTrustLevel.AGENT_GENERATED,
                    PYTHON_BACKEND_REQUIRED_MESSAGE);
        }
        if (chartProperties.isEnabled()) {
            requireUniqueSafeBackend(
                    PythonExecutionTrustLevel.FIXED_APPLICATION_SCRIPT,
                    CHART_BACKEND_REQUIRED_MESSAGE);
        }
    }

    private boolean unsafeForAnySupportedTrustLevel(PythonExecutionBackend backend) {
        for (PythonExecutionTrustLevel trustLevel : PythonExecutionTrustLevel.values()) {
            if (backend.supports(trustLevel) && !backend.productionSafe(trustLevel)) {
                return true;
            }
        }
        return false;
    }

    private void requireUniqueSafeBackend(
            PythonExecutionTrustLevel trustLevel,
            String missingMessage) {
        List<PythonExecutionBackend> eligible = backends.stream()
                .filter(backend -> backend.supports(trustLevel))
                .filter(backend -> backend.productionSafe(trustLevel))
                .toList();
        if (eligible.isEmpty()) {
            throw new IllegalStateException(missingMessage);
        }
        if (eligible.size() != 1) {
            throw new IllegalStateException(BACKEND_AMBIGUOUS_MESSAGE);
        }
    }
}
