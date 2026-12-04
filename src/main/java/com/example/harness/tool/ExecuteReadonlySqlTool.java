package com.example.harness.tool;

import com.example.harness.security.SecurityContext;
import com.example.harness.security.gateway.GatewayResult;
import com.example.harness.security.gateway.SecurityGateway;
import com.example.harness.security.gateway.SqlQueryRequest;
import com.example.harness.security.gateway.TabularResult;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** 将模型工具参数适配到统一 SecurityGateway。 */
@Component
public class ExecuteReadonlySqlTool implements AgentTool {

    private static final ToolDefinition DEFINITION = new ToolDefinition(
            "execute_readonly_sql",
            "在当前配置的 MySQL 数据库中执行一条只读 SELECT 查询；最多返回 100 行，禁止跨库、写入、锁定和多语句",
            Map.of(
                    "type", "object",
                    "properties", Map.of(
                            "sql", Map.of(
                                    "type", "string",
                                    "description", "需要执行的单条只读 SELECT 或最终返回 SELECT 的 WITH 查询")),
                    "required", List.of("sql"),
                    "additionalProperties", false));

    private final SecurityGateway securityGateway;

    public ExecuteReadonlySqlTool(SecurityGateway securityGateway) {
        this.securityGateway = securityGateway;
    }

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    /** 缺少 ToolExecutor 提供的可信上下文时失败关闭。 */
    @Override
    public ToolResult execute(ToolInvocation invocation) {
        return ToolResult.failure("SECURITY_CONTEXT_REQUIRED", "安全上下文不可用");
    }

    @Override
    public ToolResult execute(SecurityContext context, ToolInvocation invocation) {
        String sql = invocation.arguments().path("sql").asText(null);
        GatewayResult<TabularResult> result = securityGateway.executeSql(
                context,
                new SqlQueryRequest(sql));
        return result.success()
                ? ToolResult.success(result.value().json())
                : ToolResult.failure(result.errorCode(), result.message());
    }
}
