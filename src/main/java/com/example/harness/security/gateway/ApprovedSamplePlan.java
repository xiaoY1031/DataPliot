package com.example.harness.security.gateway;

import com.example.harness.security.PolicyVersion;
import com.example.harness.security.SnapshotId;

import java.util.Objects;

/** Gateway 批准后用于读取样本查询所需元数据的内部对象。 */
final class ApprovedSamplePlan {

    private final String dataSourceId;
    private final PolicyVersion policyVersion;
    private final SnapshotId snapshotId;
    private final String tableName;
    private final int limit;

    ApprovedSamplePlan(
            String dataSourceId,
            PolicyVersion policyVersion,
            SnapshotId snapshotId,
            String tableName,
            int limit) {
        this.dataSourceId = Objects.requireNonNull(dataSourceId, "dataSourceId");
        this.policyVersion = Objects.requireNonNull(policyVersion, "policyVersion");
        this.snapshotId = Objects.requireNonNull(snapshotId, "snapshotId");
        this.tableName = Objects.requireNonNull(tableName, "tableName");
        this.limit = limit;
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

    String tableName() {
        return tableName;
    }

    int limit() {
        return limit;
    }
}
