package com.example.harness.tool;

/**
 * Python 执行的安全边界。上层 Runner 只负责业务协议，后端负责进程或未来沙箱的
 * 启动、输入输出、超时和资源清理。
 */
public interface PythonExecutionBackend {

    void verifyAvailable(PythonExecutionTrustLevel trustLevel) throws PythonProcessException;

    PythonProcessResult execute(
            PythonExecutionTrustLevel trustLevel,
            PythonProcessSpec spec,
            byte[] stdinBytes) throws PythonProcessException;

    boolean supports(PythonExecutionTrustLevel trustLevel);

    boolean productionSafe(PythonExecutionTrustLevel trustLevel);

    String backendId();
}
