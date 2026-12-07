package com.example.harness.security;

/** 独立于产品 Tool Trace 的安全审计出口。 */
public interface SecurityAuditLogger {

    void record(SecurityAuditEvent event);

    /** 策略生命周期事件没有 Principal、Tool 或 Operation，单独建模避免制造虚假上下文。 */
    default void recordPolicyLoadFailure(PolicyLoadAuditEvent event) {
    }
}
