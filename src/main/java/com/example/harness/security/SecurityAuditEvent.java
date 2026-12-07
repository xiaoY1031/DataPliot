package com.example.harness.security;

import java.time.Instant;
import java.util.Objects;

/** 不包含 Tool 参数和查询结果的安全授权审计事件。 */
public record SecurityAuditEvent(
        String principalId,
        String toolName,
        String dataSourceId,
        String requestId,
        OperationKind operationKind,
        String policyVersion,
        String snapshotId,
        boolean authorized,
        Instant timestamp,
        String errorCode,
        SecurityAuditOutcome outcome) {

    public SecurityAuditEvent {
        principalId = normalize(principalId);
        toolName = normalize(toolName);
        dataSourceId = normalize(dataSourceId);
        requestId = normalize(requestId);
        policyVersion = normalize(policyVersion);
        snapshotId = normalize(snapshotId);
        Objects.requireNonNull(operationKind, "operationKind");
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

    public SecurityAuditEvent(
            String principalId,
            String toolName,
            String dataSourceId,
            String requestId,
            OperationKind operationKind,
            String policyVersion,
            String snapshotId,
            boolean authorized,
            Instant timestamp,
            String errorCode) {
        this(
                principalId,
                toolName,
                dataSourceId,
                requestId,
                operationKind,
                policyVersion,
                snapshotId,
                authorized,
                timestamp,
                errorCode,
                authorized ? SecurityAuditOutcome.ALLOWED : SecurityAuditOutcome.DENIED);
    }

    private static String normalize(String value) {
        return value == null || value.isBlank() ? "unavailable" : value;
    }
}
