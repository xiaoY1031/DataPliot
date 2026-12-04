package com.example.harness.security.gateway;

import com.example.harness.tool.ReadonlySqlValidator;

import java.util.Objects;

/** 仅能在 Gateway 包内构造的已批准执行对象。 */
final class ApprovedQueryPlan {

    private final String dataSourceId;
    private final ReadonlySqlValidator.ValidatedQuery query;
    private final int maxRows;
    private final int queryTimeoutSeconds;

    ApprovedQueryPlan(
            String dataSourceId,
            ReadonlySqlValidator.ValidatedQuery query,
            int maxRows,
            int queryTimeoutSeconds) {
        this.dataSourceId = Objects.requireNonNull(dataSourceId, "dataSourceId");
        this.query = Objects.requireNonNull(query, "query");
        if (maxRows <= 0 || queryTimeoutSeconds <= 0) {
            throw new IllegalArgumentException("查询限制必须大于 0");
        }
        this.maxRows = maxRows;
        this.queryTimeoutSeconds = queryTimeoutSeconds;
    }

    String dataSourceId() {
        return dataSourceId;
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
}
