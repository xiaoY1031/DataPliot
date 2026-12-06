package com.example.harness.tool;

import com.example.harness.security.SecurityContext;
import com.example.harness.security.gateway.GatewayResult;
import com.example.harness.security.gateway.SecurityGateway;
import com.example.harness.security.gateway.SqlQueryRequest;
import com.example.harness.security.gateway.TabularResult;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** 将受控表样本请求适配到统一 SecurityGateway。 */
@Component
public class SampleTableDataTool implements AgentTool {

    static final int DEFAULT_LIMIT = 5;
    static final int MAX_LIMIT = 10;
    static final int QUERY_TIMEOUT_SECONDS = 5;

    private static final ToolDefinition DEFINITION = new ToolDefinition(
            "sample_table_data",
            "读取当前配置数据库中指定普通表的少量真实样本；最多 10 行，拒绝敏感字段并脱敏受保护字段",
            Map.of(
                    "type", "object",
                    "properties", Map.of(
                            "table_name", Map.of(
                                    "type", "string",
                                    "description", "需要查看样本的当前数据库普通表名称"),
                            "limit", Map.of(
                                    "type", "integer",
                                    "description", "返回样本行数，默认 5，范围 1 到 10",
                                    "minimum", 1,
                                    "maximum", 10)),
                    "required", List.of("table_name"),
                    "additionalProperties", false));

    private final SecurityGateway securityGateway;

    public SampleTableDataTool(SecurityGateway securityGateway) {
        this.securityGateway = securityGateway;
    }

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    @Override
    public ToolResult execute(ToolInvocation invocation) {
        return ToolResult.failure("SECURITY_CONTEXT_REQUIRED", "安全上下文不可用");
    }

    @Override
    public ToolResult execute(SecurityContext context, ToolInvocation invocation) {
        String tableName = invocation.arguments().path("table_name").asText(null);
        int limit = invocation.arguments().has("limit")
                ? invocation.arguments().path("limit").asInt()
                : DEFAULT_LIMIT;
        GatewayResult<TabularResult> result = securityGateway.executeSql(
                context, SqlQueryRequest.tableSample(tableName, limit));
        return result.success()
                ? ToolResult.success(result.value().json())
                : ToolResult.failure(result.errorCode(), result.message());
    }
}
