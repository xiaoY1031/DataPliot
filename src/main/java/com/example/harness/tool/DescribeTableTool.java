package com.example.harness.tool;

import com.example.harness.security.SecurityContext;
import com.example.harness.security.gateway.GatewayResult;
import com.example.harness.security.gateway.MetadataRequest;
import com.example.harness.security.gateway.MetadataResult;
import com.example.harness.security.gateway.SecurityGateway;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** 将表结构请求适配到统一 SecurityGateway。 */
@Component
public class DescribeTableTool implements AgentTool {

    private static final ToolDefinition DEFINITION = new ToolDefinition(
            "describe_table",
            "查询当前配置的 MySQL 数据库中指定普通表的字段、主键、外键和索引信息；未声明外键不代表不存在业务关联",
            Map.of(
                    "type", "object",
                    "properties", Map.of(
                            "table_name", Map.of(
                                    "type", "string",
                                    "description", "需要查询结构的当前数据库普通表名称")),
                    "required", List.of("table_name"),
                    "additionalProperties", false));

    private final SecurityGateway securityGateway;

    public DescribeTableTool(SecurityGateway securityGateway) {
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
        GatewayResult<MetadataResult> result = securityGateway.readMetadata(
                context, MetadataRequest.describeTable(tableName));
        return result.success()
                ? ToolResult.success(result.value().json())
                : ToolResult.failure(result.errorCode(), result.message());
    }
}
