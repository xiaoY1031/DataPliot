package com.example.harness.security;

/** 标识安全授权事件发生在工具入口还是数据库安全网关。 */
public enum SecurityAuditStage {
    TOOL_ENTRY,
    GATEWAY_DATABASE,
    UNKNOWN
}
