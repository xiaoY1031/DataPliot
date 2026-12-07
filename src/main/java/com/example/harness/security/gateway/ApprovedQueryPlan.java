package com.example.harness.security.gateway;

import com.example.harness.security.PolicyVersion;
import com.example.harness.security.SnapshotId;
import com.example.harness.tool.ReadonlySqlValidator;

import java.util.Objects;

/** 仅能在 Gateway 包内构造的已批准执行对象。 */
final class ApprovedQueryPlan {

    private final String dataSourceId;
    private final PolicyVersion policyVersion;
    private final SnapshotId snapshotId;
    private final ReadonlySqlValidator.ValidatedQuery query;
    private final int maxRows;
    private final int queryTimeoutSeconds;
    private final QueryResultSpec resultSpec;

    ApprovedQueryPlan(
            String dataSourceId,
            PolicyVersion policyVersion,
            SnapshotId snapshotId,
            ReadonlySqlValidator.ValidatedQuery query,
            int maxRows,
            int queryTimeoutSeconds,
            QueryResultSpec resultSpec) {
        this.dataSourceId = Objects.requireNonNull(dataSourceId, "dataSourceId");
        this.policyVersion = Objects.requireNonNull(policyVersion, "policyVersion");
        this.snapshotId = Objects.requireNonNull(snapshotId, "snapshotId");
        this.query = Objects.requireNonNull(query, "query");
        if (maxRows <= 0 || queryTimeoutSeconds <= 0) {
            throw new IllegalArgumentException("查询限制必须大于 0");
        }
        this.maxRows = maxRows;
        this.queryTimeoutSeconds = queryTimeoutSeconds;
        this.resultSpec = Objects.requireNonNull(resultSpec, "resultSpec");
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

    int maxRows() {
        return maxRows;
    }

    int queryTimeoutSeconds() {
        return queryTimeoutSeconds;
    }

    QueryResultSpec resultSpec() {
        return resultSpec;
    }
}
