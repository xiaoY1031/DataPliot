package com.example.harness.security;

import java.time.Instant;
import java.util.Objects;

/** 策略加载失败时可独立记录的生命周期事件，不伪造请求上下文。 */
public record PolicyLoadAuditEvent(
        String retainedPolicyVersion,
        String retainedSnapshotId,
        Instant timestamp,
        String errorCode) {

    public PolicyLoadAuditEvent {
        retainedPolicyVersion = retainedPolicyVersion == null
                || retainedPolicyVersion.isBlank()
                ? "unavailable"
                : retainedPolicyVersion;
        retainedSnapshotId = retainedSnapshotId == null
                || retainedSnapshotId.isBlank()
                ? "unavailable"
                : retainedSnapshotId;
        Objects.requireNonNull(timestamp, "timestamp");
        if (errorCode == null || errorCode.isBlank()) {
            throw new IllegalArgumentException("策略加载失败事件必须包含稳定错误码");
        }
    }
}
