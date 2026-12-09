package com.example.harness.security;

/** 独立于产品 Tool Trace 的安全审计出口。 */
public interface SecurityAuditLogger {

    void record(SecurityAuditEvent event);

    /**
     * Artifact 事件与数据库授权事件使用同一审计出口，但保持独立事件模型。
     * 默认失败关闭，避免旧的仅数据库审计实现静默吞掉 Artifact 事件。
     */
    default void recordArtifact(ArtifactSecurityAuditEvent event) {
        throw new UnsupportedOperationException("Artifact security audit is not configured");
    }

    /** 策略生命周期事件没有 Principal、Tool 或 Operation，单独建模避免制造虚假上下文。 */
    default void recordPolicyLoadFailure(PolicyLoadAuditEvent event) {
    }
}
