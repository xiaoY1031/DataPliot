package com.example.harness.tool;

import com.example.harness.security.SecurityContext;
import com.example.harness.security.gateway.GatewayResult;
import com.example.harness.security.gateway.MetadataRequest;
import com.example.harness.security.gateway.MetadataResult;
import com.example.harness.security.gateway.SecurityGateway;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** 将普通表列表请求适配到统一 SecurityGateway。 */
@Component
public class ListTablesTool implements AgentTool {

    private static final ToolDefinition DEFINITION = new ToolDefinition(
            "list_tables",
            "列出当前配置的 MySQL 数据库中的普通表，排除视图和系统表，按表名排序；无需参数",
            Map.of(
                    "type", "object",
                    "properties", Map.of(),
                    "required", List.of(),
                    "additionalProperties", false));

    private final SecurityGateway securityGateway;

    public ListTablesTool(SecurityGateway securityGateway) {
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
        GatewayResult<MetadataResult> result = securityGateway.readMetadata(
                context, MetadataRequest.listTables());
        return result.success()
                ? ToolResult.success(result.value().json())
                : ToolResult.failure(result.errorCode(), result.message());
    }
}
