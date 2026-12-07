package com.example.harness.security.gateway;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Gateway 返回给本地分析或图表工具的受限数据集。 */
public record AnalysisDataset(byte[] json, int rowCount, long queryMs) {

    public AnalysisDataset {
        json = Objects.requireNonNull(json, "json").clone();
        if (rowCount < 0 || queryMs < 0) {
            throw new IllegalArgumentException("数据集计数和耗时不能为负数");
        }
    }

    @Override
    public byte[] json() {
        return json.clone();
    }

    public String jsonText() {
        return new String(json, StandardCharsets.UTF_8);
    }
}
