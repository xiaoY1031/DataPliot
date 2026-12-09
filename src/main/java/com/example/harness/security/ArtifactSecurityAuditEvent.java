package com.example.harness.security;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** 不包含文件路径和内容的 Artifact 对象级授权审计事件。 */
public record ArtifactSecurityAuditEvent(
        String artifactId,
        String principalId,
        String taskId,
        String requestId,
        ArtifactSecurityOperation operation,
        boolean authorized,
        Instant timestamp,
        String errorCode,
        SecurityAuditOutcome outcome) {

    public ArtifactSecurityAuditEvent {
        artifactId = normalizeArtifactId(artifactId);
        principalId = normalize(principalId);
        taskId = normalize(taskId);
        requestId = normalize(requestId);
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(timestamp, "timestamp");
        Objects.requireNonNull(outcome, "outcome");
        if (outcome == SecurityAuditOutcome.ALLOWED && !authorized) {
            throw new IllegalArgumentException("允许事件必须表示授权成功");
        }
        if (outcome == SecurityAuditOutcome.DENIED && authorized) {
            throw new IllegalArgumentException("拒绝事件不能表示授权成功");
        }
        if (outcome != SecurityAuditOutcome.ALLOWED
                && (errorCode == null || errorCode.isBlank())) {
            throw new IllegalArgumentException("拒绝或执行失败事件必须包含稳定错误码");
        }
        errorCode = outcome == SecurityAuditOutcome.ALLOWED ? null : errorCode;
    }

    private static String normalize(String value) {
        if (value == null || value.isBlank()) {
            return "unavailable";
        }
        return value.replaceAll("[\\r\\n\\t]", "_");
    }

    private static String normalizeArtifactId(String value) {
        if (value == null || value.isBlank()) {
            return "unavailable";
        }
        try {
            return UUID.fromString(value).toString();
        } catch (IllegalArgumentException e) {
            return "invalid";
        }
    }
}
