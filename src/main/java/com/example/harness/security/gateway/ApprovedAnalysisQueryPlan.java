package com.example.harness.security.gateway;

import com.example.harness.security.PolicyVersion;
import com.example.harness.security.SnapshotId;
import com.example.harness.tool.ReadonlySqlValidator;

import java.util.Objects;

/** 仅能由 Gateway 包内创建的分析查询批准对象。 */
final class ApprovedAnalysisQueryPlan {

    private final String dataSourceId;
    private final PolicyVersion policyVersion;
    private final SnapshotId snapshotId;
    private final ReadonlySqlValidator.ValidatedQuery query;
    private final AnalysisQueryRequest.Purpose purpose;
    private final int maxRows;
    private final int maxBytes;
    private final int queryTimeoutSeconds;

    ApprovedAnalysisQueryPlan(
            String dataSourceId,
            PolicyVersion policyVersion,
            SnapshotId snapshotId,
            ReadonlySqlValidator.ValidatedQuery query,
            AnalysisQueryRequest.Purpose purpose,
            int maxRows,
            int maxBytes,
            int queryTimeoutSeconds) {
        this.dataSourceId = Objects.requireNonNull(dataSourceId, "dataSourceId");
        this.policyVersion = Objects.requireNonNull(policyVersion, "policyVersion");
        this.snapshotId = Objects.requireNonNull(snapshotId, "snapshotId");
        this.query = Objects.requireNonNull(query, "query");
        this.purpose = Objects.requireNonNull(purpose, "purpose");
        if (maxRows <= 0 || maxBytes <= 0 || queryTimeoutSeconds <= 0) {
            throw new IllegalArgumentException("查询限制必须大于 0");
        }
        this.maxRows = maxRows;
        this.maxBytes = maxBytes;
        this.queryTimeoutSeconds = queryTimeoutSeconds;
    }

    String dataSourceId() {
        return dataSourceId;
    }

    PolicyVersion policyVersion() {
        return policyVersion;
    }

    SnapshotId snapshotId() {
        return snapshotId;
    }

    ReadonlySqlValidator.ValidatedQuery query() {
        return query;
    }

    AnalysisQueryRequest.Purpose purpose() {
        return purpose;
    }

    int maxRows() {
        return maxRows;
    }

    int maxBytes() {
        return maxBytes;
    }

    int queryTimeoutSeconds() {
        return queryTimeoutSeconds;
    }
}
