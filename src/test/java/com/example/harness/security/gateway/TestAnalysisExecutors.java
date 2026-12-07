package com.example.harness.security.gateway;

import java.nio.charset.StandardCharsets;

/** 为非 Gateway 包测试提供不接触数据库的分析执行器。 */
public final class TestAnalysisExecutors {

    private TestAnalysisExecutors() {
    }

    public static AnalysisQueryExecutor empty() {
        return plan -> GatewayResult.success(new AnalysisDataset(
                "{\"columns\":[],\"rows\":[],\"rowCount\":0}"
                        .getBytes(StandardCharsets.UTF_8),
                0,
                0));
    }
}
