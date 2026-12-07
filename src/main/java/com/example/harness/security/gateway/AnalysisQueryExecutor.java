package com.example.harness.security.gateway;

/** 只执行 Gateway 包内生成的分析查询批准对象，不接受裸 SQL。 */
public interface AnalysisQueryExecutor {

    GatewayResult<AnalysisDataset> execute(ApprovedAnalysisQueryPlan plan);
}
