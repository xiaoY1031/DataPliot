package com.example.harness.tool;

/** Python 执行请求的服务端固定信任级别；不得从 Tool 参数或客户端输入读取。 */
public enum PythonExecutionTrustLevel {
    AGENT_GENERATED,
    FIXED_APPLICATION_SCRIPT
}
