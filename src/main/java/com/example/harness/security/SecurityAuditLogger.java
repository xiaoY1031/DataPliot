package com.example.harness.security;

/** 独立于产品 Tool Trace 的安全审计出口。 */
public interface SecurityAuditLogger {

    void record(SecurityAuditEvent event);
}
