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
        boolean authorized,
        Instant timestamp,
        String errorCode) {

    public SecurityAuditEvent {
        principalId = normalize(principalId);
        toolName = normalize(toolName);
        dataSourceId = normalize(dataSourceId);
        requestId = normalize(requestId);
        policyVersion = normalize(policyVersion);
        Objects.requireNonNull(operationKind, "operationKind");
        Objects.requireNonNull(timestamp, "timestamp");
        if (!authorized && (errorCode == null || errorCode.isBlank())) {
            throw new IllegalArgumentException("拒绝事件必须包含稳定错误码");
        }
        errorCode = authorized ? null : errorCode;
    }

    private static String normalize(String value) {
        return value == null || value.isBlank() ? "unavailable" : value;
    }
}
