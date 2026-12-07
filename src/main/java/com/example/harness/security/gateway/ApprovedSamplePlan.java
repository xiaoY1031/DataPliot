package com.example.harness.security.gateway;

import com.example.harness.security.PolicyVersion;

import java.util.Objects;

/** Gateway 批准后用于读取样本查询所需元数据的内部对象。 */
final class ApprovedSamplePlan {

    private final String dataSourceId;
    private final PolicyVersion policyVersion;
    private final String tableName;
    private final int limit;

    ApprovedSamplePlan(
            String dataSourceId,
            PolicyVersion policyVersion,
            String tableName,
            int limit) {
        this.dataSourceId = Objects.requireNonNull(dataSourceId, "dataSourceId");
        this.policyVersion = Objects.requireNonNull(policyVersion, "policyVersion");
        this.tableName = Objects.requireNonNull(tableName, "tableName");
        this.limit = limit;
    }

    String dataSourceId() {
        return dataSourceId;
    }

    PolicyVersion policyVersion() {
        return policyVersion;
    }

    String tableName() {
        return tableName;
    }

    int limit() {
        return limit;
    }
}
