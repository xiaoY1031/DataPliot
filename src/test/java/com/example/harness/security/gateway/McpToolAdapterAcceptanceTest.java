package com.example.harness.security.gateway;

import com.example.harness.mcp.DataPilotMcpToolAdapter;
import com.example.harness.security.PrincipalResolver;
import com.example.harness.security.SecurityAuditOutcome;
import com.example.harness.security.SecurityAuditStage;
import com.example.harness.security.SecurityContextFactory;
import com.example.harness.security.SecurityTestSupport;
import com.example.harness.skill.LoadedSkill;
import com.example.harness.skill.SkillLoader;
import com.example.harness.tool.ToolExecutor;
import com.example.harness.tool.ToolRegistry;
import com.example.harness.trace.ToolTraceRecorder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpStatelessServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringJUnitConfig(classes = {
        ToolExecutorStandaloneAcceptanceTest.TestConfiguration.class,
        McpToolAdapterAcceptanceTest.McpTestConfiguration.class})
class McpToolAdapterAcceptanceTest {

    private static final Set<String> DATABASE_TOOLS = Set.of(
            "list_tables",
            "describe_table",
            "search_schema",
            "sample_table_data",
            "execute_readonly_sql");

    @Autowired
    private DataPilotMcpToolAdapter adapter;

    @Autowired
    private ToolRegistry toolRegistry;

    @Autowired
    private ToolExecutor toolExecutor;

    @Autowired
    private SecurityContextFactory securityContextFactory;

    @Autowired
    private McpJsonMapper jsonMapper;

    @Autowired
    private ToolTraceRecorder traceRecorder;

    @Autowired
    private ToolExecutorStandaloneAcceptanceTest.RecordingSecurityAuditLogger auditLogger;

    @Autowired
    private ToolExecutorStandaloneAcceptanceTest.RecordingDatabaseBackends databaseBackends;

    @Autowired
    private CountingSkillLoader skillLoader;

    @BeforeEach
    void resetRecorders() {
        auditLogger.reset();
        databaseBackends.reset();
        skillLoader.reset();
        MDC.clear();
    }

    @AfterEach
    void clearMdc() {
        MDC.clear();
        auditLogger.reset();
    }

    @ParameterizedTest(name = "MCP handler executes {0} through Core")
    @MethodSource("toolCalls")
    void sixHandlersExecuteThroughToolExecutorGatewayAuditAndTrace(
            String toolName,
            Map<String, Object> arguments,
            String expectedContent) {
        var result = call(adapter, toolName, arguments);

        assertEquals(Boolean.FALSE, result.isError(), () -> text(result));
        assertTrue(text(result).contains(expectedContent));
        var entryEvent = auditLogger.events().stream()
                .filter(event -> toolName.equals(event.toolName()))
                .filter(event -> event.stage() == SecurityAuditStage.TOOL_ENTRY)
                .filter(event -> event.outcome() == SecurityAuditOutcome.ALLOWED)
                .findFirst()
                .orElseThrow();
        assertNotNull(entryEvent.taskId());
        assertNotNull(entryEvent.requestId());

        JsonNode trace = traceRecorder.traceFor(entryEvent.taskId());
        assertNotNull(trace);
        assertEquals(toolName, trace.path("records").get(0).path("toolName").asText());
        assertFalse(trace.path("records").get(0).path("toolCallId").asText().isBlank());

        if (DATABASE_TOOLS.contains(toolName)) {
            assertTrue(databaseBackends.invocationCount() > 0);
            assertTrue(auditLogger.eventsFor(entryEvent.requestId()).stream().anyMatch(event ->
                    event.stage() == SecurityAuditStage.GATEWAY_DATABASE
                            && event.outcome() == SecurityAuditOutcome.ALLOWED));
            assertTrue(auditLogger.eventsFor(entryEvent.requestId()).stream().anyMatch(event ->
                    event.stage() == SecurityAuditStage.GATEWAY_DATABASE_EXECUTION
                            && event.outcome() == SecurityAuditOutcome.ALLOWED));
            assertEquals(0, skillLoader.invocationCount());
        } else {
            assertEquals("load_skill", toolName);
            assertEquals(0, databaseBackends.invocationCount());
            assertEquals(1, skillLoader.invocationCount());
        }
    }

    @org.junit.jupiter.api.Test
    void unauthorizedPrincipalIsRejectedBeforeDatabaseAndSkillExecution() {
        DataPilotMcpToolAdapter unauthorizedAdapter = new DataPilotMcpToolAdapter(
                toolRegistry,
                toolExecutor,
                () -> SecurityTestSupport.principal("mcp-unauthorized"),
                securityContextFactory,
                jsonMapper);

        var databaseResult = call(unauthorizedAdapter, "list_tables", Map.of());
        var skillResult = call(
                unauthorizedAdapter, "load_skill", Map.of("name", "data-analysis"));

        assertEquals(Boolean.TRUE, databaseResult.isError());
        assertEquals(Boolean.TRUE, skillResult.isError());
        assertTrue(text(databaseResult).contains("SECURITY_PRINCIPAL_UNKNOWN"));
        assertTrue(text(skillResult).contains("SECURITY_PRINCIPAL_UNKNOWN"));
        assertEquals(0, databaseBackends.invocationCount());
        assertEquals(0, skillLoader.invocationCount());
    }

    @org.junit.jupiter.api.Test
    void entryAuditFailureFailsClosedBeforeDatabaseAndSkillExecution() {
        auditLogger.failOnAttempt(1);
        var databaseResult = call(adapter, "list_tables", Map.of());

        assertEquals(Boolean.TRUE, databaseResult.isError());
        assertTrue(text(databaseResult).contains("SECURITY_AUDIT_UNAVAILABLE"));
        assertEquals(0, databaseBackends.invocationCount());

        auditLogger.reset();
        auditLogger.failOnAttempt(1);
        var skillResult = call(adapter, "load_skill", Map.of("name", "data-analysis"));

        assertEquals(Boolean.TRUE, skillResult.isError());
        assertTrue(text(skillResult).contains("SECURITY_AUDIT_UNAVAILABLE"));
        assertEquals(0, skillLoader.invocationCount());
    }

    private McpSchema.CallToolResult call(
            DataPilotMcpToolAdapter targetAdapter,
            String toolName,
            Map<String, Object> arguments) {
        McpStatelessServerFeatures.SyncToolSpecification specification =
                targetAdapter.toolSpecifications().stream()
                        .filter(candidate -> toolName.equals(candidate.tool().name()))
                        .findFirst()
                        .orElseThrow();
        return specification.callHandler().apply(
                McpTransportContext.EMPTY,
                new McpSchema.CallToolRequest(toolName, arguments));
    }

    private String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    private static Stream<Arguments> toolCalls() {
        return Stream.of(
                Arguments.of("list_tables", Map.of(), "orders"),
                Arguments.of("describe_table", Map.of("table_name", "orders"), "amount"),
                Arguments.of("search_schema", Map.of("keywords", List.of("订单")), "match_count"),
                Arguments.of("sample_table_data", Map.of(
                        "table_name", "orders", "limit", 2), "sample-marker"),
                Arguments.of("execute_readonly_sql", Map.of(
                        "sql", "SELECT COUNT(*) AS total FROM orders"), "sql-marker"),
                Arguments.of("load_skill", Map.of("name", "data-analysis"), "Data Analysis"));
    }

    @Configuration(proxyBeanMethods = false)
    static class McpTestConfiguration {

        @Bean
        @Primary
        CountingSkillLoader countingSkillLoader() {
            return new CountingSkillLoader("skills");
        }

        @Bean
        PrincipalResolver principalResolver() {
            return SecurityTestSupport::principal;
        }

        @Bean
        McpJsonMapper mcpJsonMapper(ObjectMapper objectMapper) {
            return new JacksonMcpJsonMapper(objectMapper);
        }

        @Bean
        DataPilotMcpToolAdapter dataPilotMcpToolAdapter(
                ToolRegistry toolRegistry,
                ToolExecutor toolExecutor,
                PrincipalResolver principalResolver,
                SecurityContextFactory securityContextFactory,
                McpJsonMapper jsonMapper) {
            return new DataPilotMcpToolAdapter(
                    toolRegistry,
                    toolExecutor,
                    principalResolver,
                    securityContextFactory,
                    jsonMapper);
        }
    }

    static final class CountingSkillLoader extends SkillLoader {

        private final AtomicInteger invocations = new AtomicInteger();

        CountingSkillLoader(String skillsDirectory) {
            super(skillsDirectory);
        }

        @Override
        public LoadedSkill load(String name) {
            invocations.incrementAndGet();
            return super.load(name);
        }

        int invocationCount() {
            return invocations.get();
        }

        void reset() {
            invocations.set(0);
        }
    }
}
