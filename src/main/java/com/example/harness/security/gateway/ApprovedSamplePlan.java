package com.example.harness.security.gateway;

import java.util.Objects;

/** Gateway 批准后用于读取样本查询所需元数据的内部对象。 */
final class ApprovedSamplePlan {

    private final String dataSourceId;
    private final String tableName;
    private final int limit;

    ApprovedSamplePlan(String dataSourceId, String tableName, int limit) {
        this.dataSourceId = Objects.requireNonNull(dataSourceId, "dataSourceId");
        this.tableName = Objects.requireNonNull(tableName, "tableName");
        this.limit = limit;
    }

    String dataSourceId() {
        return dataSourceId;
    }

    String tableName() {
        return tableName;
    }

    int limit() {
        return limit;
    }
}
