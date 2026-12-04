package com.example.harness.security.gateway;

/** 仅执行 Gateway 包内生成的 ApprovedQueryPlan，不接受裸 SQL。 */
public interface QueryExecutor {

    GatewayResult<TabularResult> execute(ApprovedQueryPlan plan);
}
