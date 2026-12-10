package com.example.harness.mcp;

import com.example.harness.security.PrincipalResolver;
import com.example.harness.security.SecurityContext;
import com.example.harness.security.SecurityContextFactory;
import com.example.harness.security.SecurityTestSupport;
import com.example.harness.tool.AgentTool;
import com.example.harness.tool.ToolDefinition;
import com.example.harness.tool.ToolExecutor;
import com.example.harness.tool.ToolRegistry;
import com.example.harness.tool.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpStatelessServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DataPilotMcpToolAdapterTest {

    private static final List<String> CORE_TOOL_NAMES = List.of(
            "describe_table",
            "execute_readonly_sql",
            "list_tables",
            "load_skill",
            "sample_table_data",
            "search_schema");

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void mapsExactlySixCoreDefinitionsWithoutDuplicatingSchemas() {
        ToolRegistry registry = registry(true);
        DataPilotMcpToolAdapter adapter = adapter(
                registry,
                mock(ToolExecutor.class),
                () -> SecurityTestSupport.principal());

        List<McpStatelessServerFeatures.SyncToolSpecification> specifications =
                adapter.toolSpecifications();

        assertEquals(CORE_TOOL_NAMES,
                specifications.stream().map(specification -> specification.tool().name()).toList());
        for (var specification : specifications) {
            var definition = registry.listDefinitions().stream()
                    .filter(candidate -> candidate.name().equals(specification.tool().name()))
                    .findFirst()
                    .orElseThrow();
            assertEquals(definition.description(), specification.tool().description());
            assertEquals(definition.parameters(), specification.tool().inputSchema());
        }
        assertFalse(specifications.stream().anyMatch(
                specification -> "generate_chart".equals(specification.tool().name())));
    }

    @Test
    void missingCoreDefinitionFailsServerRegistrationClosed() {
        List<AgentTool> tools = new ArrayList<>(coreTools());
        tools.removeIf(tool -> "load_skill".equals(tool.definition().name()));
        DataPilotMcpToolAdapter adapter = adapter(
                new ToolRegistry(tools),
                mock(ToolExecutor.class),
                () -> SecurityTestSupport.principal());

        IllegalStateException error = assertThrows(
                IllegalStateException.class, adapter::toolSpecifications);

        assertTrue(error.getMessage().contains("load_skill"));
    }

    @Test
    void everyCallResolvesPrincipalAndUsesIndependentServerIdentifiers() throws Exception {
        ToolExecutor executor = mock(ToolExecutor.class);
        List<SecurityContext> contexts = new CopyOnWriteArrayList<>();
        List<String> callIds = new CopyOnWriteArrayList<>();
        when(executor.execute(any(SecurityContext.class), anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    SecurityContext context = invocation.getArgument(0);
                    contexts.add(context);
                    callIds.add(invocation.getArgument(1));
                    assertEquals(context.taskId(), MDC.get("taskId"));
                    return ToolResult.success("ok-" + invocation.getArgument(2));
                });
        PrincipalResolver resolver = mock(PrincipalResolver.class);
        when(resolver.resolvePrincipal()).thenReturn(SecurityTestSupport.principal());
        DataPilotMcpToolAdapter adapter = adapter(registry(false), executor, resolver);
        var specification = specification(adapter, "list_tables");

        var pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<String>> calls = java.util.stream.IntStream.range(0, 12)
                    .mapToObj(index -> (Callable<String>) () -> {
                        var result = call(specification, Map.of());
                        assertEquals(Boolean.FALSE, result.isError());
                        return MDC.get("taskId");
                    })
                    .toList();
            for (var future : pool.invokeAll(calls)) {
                assertNull(future.get(), "MCP 调用完成后线程 MDC 必须清理");
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(12, contexts.size());
        assertEquals(12, new HashSet<>(contexts.stream().map(SecurityContext::taskId).toList()).size());
        assertEquals(12, new HashSet<>(contexts.stream().map(SecurityContext::requestId).toList()).size());
        assertEquals(12, new HashSet<>(callIds).size());
        assertTrue(contexts.stream().allMatch(context -> "default".equals(context.dataSourceId())));
        verify(resolver, times(12)).resolvePrincipal();
    }

    @Test
    void preservesPreviousMdcAndMapsToolFailuresAsMcpErrors() {
        ToolExecutor executor = mock(ToolExecutor.class);
        when(executor.execute(any(SecurityContext.class), anyString(), anyString(), anyString()))
                .thenReturn(ToolResult.failure("SECURITY_POLICY_DENIED", "安全策略拒绝访问"));
        DataPilotMcpToolAdapter adapter = adapter(
                registry(false), executor, () -> SecurityTestSupport.principal());
        MDC.put("taskId", "outer-task");

        var result = call(specification(adapter, "list_tables"), Map.of());

        assertEquals(Boolean.TRUE, result.isError());
        assertEquals("工具错误[SECURITY_POLICY_DENIED]：安全策略拒绝访问", text(result));
        assertEquals("outer-task", MDC.get("taskId"));
    }

    @Test
    void principalResolutionFailureClosesMdcAndNeverInvokesExecutor() {
        ToolExecutor executor = mock(ToolExecutor.class);
        DataPilotMcpToolAdapter adapter = adapter(registry(false), executor, () -> {
            throw new IllegalStateException("untrusted request");
        });

        var result = call(specification(adapter, "load_skill"), Map.of("name", "data-analysis"));

        assertEquals(Boolean.TRUE, result.isError());
        assertEquals("工具错误[SECURITY_PRINCIPAL_UNKNOWN]：安全授权被拒绝", text(result));
        assertNull(MDC.get("taskId"));
        verify(executor, never()).execute(any(), anyString(), anyString(), anyString());
    }

    @Test
    void executorExceptionBecomesToolErrorAndCleansMdc() {
        ToolExecutor executor = mock(ToolExecutor.class);
        when(executor.execute(any(SecurityContext.class), anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("simulated failure"));
        DataPilotMcpToolAdapter adapter = adapter(
                registry(false), executor, () -> SecurityTestSupport.principal());

        var result = call(specification(adapter, "load_skill"), Map.of("name", "data-analysis"));

        assertEquals(Boolean.TRUE, result.isError());
        assertEquals("工具错误[EXECUTION_ERROR]：工具执行失败", text(result));
        assertNull(MDC.get("taskId"));
    }

    @Test
    void clientDataSourceArgumentCannotChangeServerContext() {
        ToolExecutor executor = mock(ToolExecutor.class);
        List<SecurityContext> contexts = new ArrayList<>();
        List<String> rawArguments = new ArrayList<>();
        when(executor.execute(any(SecurityContext.class), anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    contexts.add(invocation.getArgument(0));
                    rawArguments.add(invocation.getArgument(3));
                    return ToolResult.failure("INVALID_ARGUMENTS", "不支持的参数：dataSourceId");
                });
        DataPilotMcpToolAdapter adapter = adapter(
                registry(false), executor, () -> SecurityTestSupport.principal());

        var result = call(specification(adapter, "list_tables"), Map.of(
                "dataSourceId", "attacker-controlled"));

        assertEquals(Boolean.TRUE, result.isError());
        assertEquals("default", contexts.get(0).dataSourceId());
        assertTrue(rawArguments.get(0).contains("attacker-controlled"));
    }

    private DataPilotMcpToolAdapter adapter(
            ToolRegistry registry,
            ToolExecutor executor,
            PrincipalResolver resolver) {
        return new DataPilotMcpToolAdapter(
                registry,
                executor,
                resolver,
                new SecurityContextFactory("default"),
                new JacksonMcpJsonMapper(new ObjectMapper()));
    }

    private McpStatelessServerFeatures.SyncToolSpecification specification(
            DataPilotMcpToolAdapter adapter,
            String name) {
        return adapter.toolSpecifications().stream()
                .filter(candidate -> name.equals(candidate.tool().name()))
                .findFirst()
                .orElseThrow();
    }

    private McpSchema.CallToolResult call(
            McpStatelessServerFeatures.SyncToolSpecification specification,
            Map<String, Object> arguments) {
        return specification.callHandler().apply(
                McpTransportContext.EMPTY,
                new McpSchema.CallToolRequest(specification.tool().name(), arguments));
    }

    private String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    private ToolRegistry registry(boolean includeExtraTool) {
        List<AgentTool> tools = new ArrayList<>(coreTools());
        if (includeExtraTool) {
            tools.add(tool("generate_chart", Map.of()));
        }
        return new ToolRegistry(tools);
    }

    private List<AgentTool> coreTools() {
        return List.of(
                tool("list_tables", Map.of()),
                tool("describe_table", Map.of("table_name", Map.of("type", "string"))),
                tool("search_schema", Map.of("keywords", Map.of("type", "array"))),
                tool("sample_table_data", Map.of("table_name", Map.of("type", "string"))),
                tool("execute_readonly_sql", Map.of("sql", Map.of("type", "string"))),
                tool("load_skill", Map.of("name", Map.of("type", "string"))));
    }

    private AgentTool tool(String name, Map<String, Object> properties) {
        AgentTool tool = mock(AgentTool.class);
        when(tool.definition()).thenReturn(new ToolDefinition(
                name,
                "description-" + name,
                Map.of(
                        "type", "object",
                        "properties", properties,
                        "required", List.copyOf(properties.keySet()),
                        "additionalProperties", false)));
        return tool;
    }
}
