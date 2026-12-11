package com.example.harness.security;

/** 对调用方稳定、且不暴露策略内部细节的安全错误。 */
public enum SecurityErrorCode {
    CONTEXT_REQUIRED("SECURITY_CONTEXT_REQUIRED", "安全上下文不可用"),
    PRINCIPAL_UNKNOWN("SECURITY_PRINCIPAL_UNKNOWN", "安全授权被拒绝"),
    TOOL_UNKNOWN("SECURITY_TOOL_UNKNOWN", "安全授权被拒绝"),
    DATASOURCE_UNKNOWN("SECURITY_DATASOURCE_UNKNOWN", "安全授权被拒绝"),
    OPERATION_NOT_AUTHORIZED("SECURITY_OPERATION_NOT_AUTHORIZED", "安全授权被拒绝"),
    CONTEXT_MISMATCH("SECURITY_CONTEXT_MISMATCH", "安全上下文与调用不一致"),
    POLICY_DENIED("SECURITY_POLICY_DENIED", "安全策略拒绝访问"),
    POLICY_UNAVAILABLE("SECURITY_POLICY_UNAVAILABLE", "安全策略不可用"),
    POLICY_INVALID("SECURITY_POLICY_INVALID", "安全策略不可用"),
    POLICY_FEATURE_UNSUPPORTED("POLICY_FEATURE_UNSUPPORTED", "安全策略包含当前版本不支持的配置"),
    POLICY_VERSION_CONFLICT("POLICY_VERSION_CONFLICT", "安全策略版本与已加载内容冲突"),
    AUTHORIZATION_FAILED("SECURITY_AUTHORIZATION_FAILED", "安全授权服务不可用"),
    AUDIT_UNAVAILABLE("SECURITY_AUDIT_UNAVAILABLE", "安全审计不可用"),
    AUDIT_COMPLETION_UNAVAILABLE(
            "SECURITY_AUDIT_COMPLETION_UNAVAILABLE",
            "操作可能已经执行，但完成审计记录无法确认；禁止自动重试。"),
    RESOURCE_DENIED("SECURITY_RESOURCE_DENIED", "资源访问被拒绝"),
    TASK_ACCESS_DENIED("SECURITY_TASK_ACCESS_DENIED", "任务不可访问");

    private final String code;
    private final String publicMessage;

    SecurityErrorCode(String code, String publicMessage) {
        this.code = code;
        this.publicMessage = publicMessage;
    }

    public String code() {
        return code;
    }

    public String publicMessage() {
        return publicMessage;
    }
}
