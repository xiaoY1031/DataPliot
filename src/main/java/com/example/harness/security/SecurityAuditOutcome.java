package com.example.harness.security;

/** 安全审计事件的阶段结果，区分授权拒绝与授权后的执行失败。 */
public enum SecurityAuditOutcome {
    ALLOWED,
    DENIED,
    EXECUTION_FAILED
}
