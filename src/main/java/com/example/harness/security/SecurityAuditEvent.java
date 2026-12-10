package com.example.harness.security;

import java.time.Instant;
import java.util.Objects;

/** 不包含 Tool 参数、SQL 和查询结果的安全审计事件。 */
public record SecurityAuditEvent(
        String principalId,
        String toolName,
        String dataSourceId,
        String taskId,
        String toolCallId,
        String requestId,
        SecurityAuditStage stage,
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
        taskId = normalize(taskId);
        toolCallId = normalizeOptional(toolCallId);
        requestId = normalize(requestId);
        policyVersion = normalize(policyVersion);
        snapshotId = normalize(snapshotId);
        Objects.requireNonNull(stage, "stage");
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
            String taskId,
            String requestId,
            SecurityAuditStage stage,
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
                taskId,
                null,
                requestId,
                stage,
                operationKind,
                policyVersion,
                snapshotId,
                authorized,
                timestamp,
                errorCode,
                authorized ? SecurityAuditOutcome.ALLOWED : SecurityAuditOutcome.DENIED);
    }

    /** 支持显式关联 toolCallId 并按 authorized 推导 outcome。 */
    public SecurityAuditEvent(
            String principalId,
            String toolName,
            String dataSourceId,
            String taskId,
            String toolCallId,
            String requestId,
            SecurityAuditStage stage,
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
                taskId,
                toolCallId,
                requestId,
                stage,
                operationKind,
                policyVersion,
                snapshotId,
                authorized,
                timestamp,
                errorCode,
                authorized ? SecurityAuditOutcome.ALLOWED : SecurityAuditOutcome.DENIED);
    }

    /** 保留 Batch 2B-4A 之前可显式指定 stage 和 outcome 的构造方式。 */
    public SecurityAuditEvent(
            String principalId,
            String toolName,
            String dataSourceId,
            String taskId,
            String requestId,
            SecurityAuditStage stage,
            OperationKind operationKind,
            String policyVersion,
            String snapshotId,
            boolean authorized,
            Instant timestamp,
            String errorCode,
            SecurityAuditOutcome outcome) {
        this(
                principalId,
                toolName,
                dataSourceId,
                taskId,
                null,
                requestId,
                stage,
                operationKind,
                policyVersion,
                snapshotId,
                authorized,
                timestamp,
                errorCode,
                outcome);
    }

    /** 兼容 Batch 4 之前可显式指定 outcome 的构造路径。 */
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
            String errorCode,
            SecurityAuditOutcome outcome) {
        this(
                principalId,
                toolName,
                dataSourceId,
                null,
                null,
                requestId,
                SecurityAuditStage.UNKNOWN,
                operationKind,
                policyVersion,
                snapshotId,
                authorized,
                timestamp,
                errorCode,
                outcome);
    }

    /** 兼容 Batch 4 之前按 authorized 推导 outcome 的构造路径。 */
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
                null,
                null,
                requestId,
                SecurityAuditStage.UNKNOWN,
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

    private static String normalizeOptional(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
