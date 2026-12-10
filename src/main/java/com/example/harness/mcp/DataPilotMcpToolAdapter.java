package com.example.harness.mcp;

import com.example.harness.security.PrincipalResolver;
import com.example.harness.security.SecurityContextFactory;
import com.example.harness.tool.ToolExecutor;
import com.example.harness.tool.ToolRegistry;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpStatelessServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 将六个 DataPilot Core Tool 映射到 MCP，并把调用统一交给 ToolExecutor。 */
public final class DataPilotMcpToolAdapter {

    private static final Set<String> CORE_TOOL_NAMES = Set.of(
            "list_tables",
            "describe_table",
            "search_schema",
            "sample_table_data",
            "execute_readonly_sql",
            "load_skill");

    private final ToolRegistry toolRegistry;
    private final ToolExecutor toolExecutor;
    private final PrincipalResolver principalResolver;
    private final SecurityContextFactory securityContextFactory;
    private final McpJsonMapper jsonMapper;

    public DataPilotMcpToolAdapter(
            ToolRegistry toolRegistry,
            ToolExecutor toolExecutor,
            PrincipalResolver principalResolver,
            SecurityContextFactory securityContextFactory,
            McpJsonMapper jsonMapper) {
        this.toolRegistry = toolRegistry;
        this.toolExecutor = toolExecutor;
        this.principalResolver = principalResolver;
        this.securityContextFactory = securityContextFactory;
        this.jsonMapper = jsonMapper;
    }

    public List<McpStatelessServerFeatures.SyncToolSpecification> toolSpecifications() {
        var definitions = toolRegistry.listDefinitions().stream()
                .filter(definition -> CORE_TOOL_NAMES.contains(definition.name()))
                .toList();
        Set<String> registeredNames = definitions.stream()
                .map(definition -> definition.name())
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        if (!registeredNames.equals(CORE_TOOL_NAMES)) {
            Set<String> missingNames = new java.util.HashSet<>(CORE_TOOL_NAMES);
            missingNames.removeAll(registeredNames);
            throw new IllegalStateException("MCP 缺少 Core Tool 定义：" + missingNames);
        }

        return definitions.stream()
                .map(definition -> {
                    String toolName = definition.name();
                    McpSchema.Tool mcpTool = McpSchema.Tool.builder()
                            .name(toolName)
                            .description(definition.description())
                            .inputSchema(definition.parameters())
                            .build();
                    return McpStatelessServerFeatures.SyncToolSpecification.builder()
                            .tool(mcpTool)
                            .callHandler((transportContext, request) -> call(toolName, request))
                            .build();
                })
                .toList();
    }

    private McpSchema.CallToolResult call(
            String toolName,
            McpSchema.CallToolRequest request) {
        if (request == null) {
            return failure("INVALID_ARGUMENTS", "MCP Tool 请求不能为空");
        }

        try (McpInvocationContext invocation = McpInvocationContext.open()) {
            try {
                var principal = principalResolver.resolvePrincipal();
                try {
                    var securityContext = securityContextFactory.create(
                            principal, toolName, invocation.taskId());

                    final String rawArguments;
                    try {
                        rawArguments = jsonMapper.writeValueAsString(
                                request.arguments() == null ? Map.of() : request.arguments());
                    } catch (IOException | RuntimeException exception) {
                        return failure("INVALID_ARGUMENTS", "参数不是有效 JSON");
                    }

                    try {
                        var result = toolExecutor.execute(
                                securityContext,
                                invocation.toolCallId(),
                                toolName,
                                rawArguments);
                        return McpSchema.CallToolResult.builder()
                                .addTextContent(result.toModelContent())
                                .isError(!result.success())
                                .build();
                    } catch (RuntimeException exception) {
                        return failure("EXECUTION_ERROR", "工具执行失败");
                    }
                } catch (RuntimeException exception) {
                    return failure("SECURITY_CONTEXT_REQUIRED", "安全上下文不可用");
                }
            } catch (RuntimeException exception) {
                return failure("SECURITY_PRINCIPAL_UNKNOWN", "安全授权被拒绝");
            }
        }
    }

    private McpSchema.CallToolResult failure(String errorCode, String message) {
        return McpSchema.CallToolResult.builder()
                .addTextContent("工具错误[" + errorCode + "]：" + message)
                .isError(true)
                .build();
    }
}
