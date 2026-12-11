package com.example.harness.security;

/** 标识安全事件发生在工具入口、工具完成、数据库网关执行前或数据库执行完成阶段。 */
public enum SecurityAuditStage {
    TOOL_ENTRY,
    TOOL_COMPLETION,
    GATEWAY_DATABASE,
    GATEWAY_DATABASE_EXECUTION,
    UNKNOWN
}
