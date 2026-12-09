package com.example.harness.tool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 仅限 Development 的宿主机本地进程后端。它保留现有超时和输入输出治理，
 * 但不提供操作系统沙箱隔离，绝不能注册到 Production。
 */
@Component
@Profile("development & !production")
public final class LocalProcessPythonExecutionBackend implements PythonExecutionBackend {

    public static final String BACKEND_ID = "local-process-development-only";
    private static final Logger log = LoggerFactory.getLogger(
            LocalProcessPythonExecutionBackend.class);

    private final PythonProcessRunner processRunner;

    @Autowired
    public LocalProcessPythonExecutionBackend(PythonAnalysisProperties properties) {
        this(new PythonProcessRunner(properties));
        log.warn("Python 本地进程执行后端已注册，仅允许 Development 使用；"
                + "该模式不具备操作系统沙箱隔离能力 backend={}", BACKEND_ID);
    }

    LocalProcessPythonExecutionBackend(PythonProcessRunner processRunner) {
        this.processRunner = processRunner;
    }

    @Override
    public void verifyAvailable(PythonExecutionTrustLevel trustLevel)
            throws PythonProcessException {
        requireSupported(trustLevel);
        processRunner.verifyInterpreterAvailable();
    }

    @Override
    public PythonProcessResult execute(
            PythonExecutionTrustLevel trustLevel,
            PythonProcessSpec spec,
            byte[] stdinBytes) throws PythonProcessException {
        requireSupported(trustLevel);
        return processRunner.execute(spec, stdinBytes);
    }

    @Override
    public boolean supports(PythonExecutionTrustLevel trustLevel) {
        return trustLevel != null;
    }

    @Override
    public boolean productionSafe(PythonExecutionTrustLevel trustLevel) {
        return false;
    }

    @Override
    public String backendId() {
        return BACKEND_ID;
    }

    private void requireSupported(PythonExecutionTrustLevel trustLevel)
            throws PythonProcessException {
        if (!supports(trustLevel)) {
            throw new PythonProcessException(
                    "PYTHON_EXECUTION_POLICY_REJECTED",
                    "Python 执行请求缺少可信的服务端信任级别。");
        }
    }
}
