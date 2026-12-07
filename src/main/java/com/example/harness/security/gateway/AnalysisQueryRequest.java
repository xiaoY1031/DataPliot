package com.example.harness.security.gateway;

import java.util.Objects;

/** 工具提交给 Gateway 的分析取数请求；用途由服务端工具适配器固定。 */
public final class AnalysisQueryRequest {

    enum Purpose {
        PYTHON("run_python_analysis", "SENSITIVE_FIELD_NOT_ANALYZABLE",
                "Python 分析不能直接使用需脱敏字段，请从 SQL 投影中移除这些字段或只查询安全的聚合结果。"),
        CHART("generate_chart", "SENSITIVE_FIELD_NOT_CHARTABLE",
                "图表不能直接使用需脱敏字段，请移除这些字段或只查询安全的聚合结果。");

        private final String toolName;
        private final String sensitiveFieldErrorCode;
        private final String sensitiveFieldMessage;

        Purpose(
                String toolName,
                String sensitiveFieldErrorCode,
                String sensitiveFieldMessage) {
            this.toolName = toolName;
            this.sensitiveFieldErrorCode = sensitiveFieldErrorCode;
            this.sensitiveFieldMessage = sensitiveFieldMessage;
        }

        String toolName() {
            return toolName;
        }

        String sensitiveFieldErrorCode() {
            return sensitiveFieldErrorCode;
        }

        String sensitiveFieldMessage() {
            return sensitiveFieldMessage;
        }
    }

    private final String sql;
    private final Purpose purpose;

    private AnalysisQueryRequest(String sql, Purpose purpose) {
        this.sql = sql;
        this.purpose = Objects.requireNonNull(purpose, "purpose");
    }

    public static AnalysisQueryRequest forPython(String sql) {
        return new AnalysisQueryRequest(sql, Purpose.PYTHON);
    }

    public static AnalysisQueryRequest forChart(String sql) {
        return new AnalysisQueryRequest(sql, Purpose.CHART);
    }

    String sql() {
        return sql;
    }

    Purpose purpose() {
        return purpose;
    }

    String expectedToolName() {
        return purpose.toolName();
    }
}
