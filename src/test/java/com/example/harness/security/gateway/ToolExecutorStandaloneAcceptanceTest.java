package com.example.harness.security.gateway;

import com.example.harness.agent.AgentLoop;
import com.example.harness.agent.AgentRuntime;
import com.example.harness.llm.LlmClient;
import com.example.harness.security.AuthorizationDecision;
import com.example.harness.security.ExactToolAuthorizer;
import com.example.harness.security.OperationKind;
import com.example.harness.security.PolicyAccess;
import com.example.harness.security.PolicyEngine;
import com.example.harness.security.PolicySnapshot;
import com.example.harness.security.Principal;
import com.example.harness.security.SecurityAuditEvent;
import com.example.harness.security.SecurityAuditLogger;
import com.example.harness.security.SecurityAuditOutcome;
import com.example.harness.security.SecurityAuditStage;
import com.example.harness.security.SecurityContext;
import com.example.harness.security.SecurityContextFactory;
import com.example.harness.security.SecurityErrorCode;
import com.example.harness.security.SecurityTestSupport;
import com.example.harness.security.ToolAuthorizer;
import com.example.harness.skill.LoadSkillTool;
import com.example.harness.skill.SkillLoader;
import com.example.harness.task.TaskStore;
import com.example.harness.tool.AgentTool;
import com.example.harness.tool.ChartGenerationProperties;
import com.example.harness.tool.DatabaseToolProperties;
import com.example.harness.tool.DescribeTableTool;
import com.example.harness.tool.ExecuteReadonlySqlTool;
import com.example.harness.tool.ListTablesTool;
import com.example.harness.tool.PythonAnalysisProperties;
import com.example.harness.tool.ReadonlySqlValidator;
import com.example.harness.tool.SampleTableDataTool;
import com.example.harness.tool.SearchSchemaTool;
import com.example.harness.tool.SensitiveFieldPolicy;
import com.example.harness.tool.ToolDefinition;
import com.example.harness.tool.ToolExecutor;
import com.example.harness.tool.ToolInvocation;
import com.example.harness.tool.ToolRegistry;
import com.example.harness.tool.ToolResult;
import com.example.harness.trace.ToolTraceRecorder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringJUnitConfig(ToolExecutorStandaloneAcceptanceTest.TestConfiguration.class)
class ToolExecutorStandaloneAcceptanceTest {

    private static final Set<String> DATABASE_TOOLS = Set.of(
            "list_tables",
            "describe_table",
            "search_schema",
            "sample_table_data",
            "execute_readonly_sql");

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private ToolRegistry toolRegistry;

    @Autowired
    private ToolExecutor toolExecutor;

    @Autowired
    private SecurityContextFactory securityContextFactory;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ToolTraceRecorder traceRecorder;

    @Autowired
    private RecordingSecurityAuditLogger auditLogger;

    @Autowired
    private RecordingDatabaseBackends databaseBackends;

    private Principal principal;

    @BeforeEach
    void resetRecorders() {
        principal = SecurityTestSupport.principal();
        auditLogger.reset();
        databaseBackends.reset();
        MDC.clear();
    }

    @AfterEach
    void clearMdc() {
        MDC.clear();
        auditLogger.reset();
    }

    @Test
    void springContextBuildsCoreExecutionEnvironmentWithoutDemoAgentDependencies() {
        assertNotNull(toolRegistry);
        assertNotNull(toolExecutor);
        assertNotNull(securityContextFactory);
        assertTrue(applicationContext.getBeansOfType(AgentLoop.class).isEmpty());
        assertTrue(applicationContext.getBeansOfType(AgentRuntime.class).isEmpty());
        assertTrue(applicationContext.getBeansOfType(TaskStore.class).isEmpty());
        assertTrue(applicationContext.getBeansOfType(LlmClient.class).isEmpty());
        assertEquals(Set.of(
                        "list_tables",
                        "describe_table",
                        "search_schema",
                        "sample_table_data",
                        "execute_readonly_sql",
                        "load_skill"),
                toolRegistry.listDefinitions().stream()
                        .map(ToolDefinition::name)
                        .collect(java.util.stream.Collectors.toSet()));
    }

    @ParameterizedTest(name = "{0} executes without AgentLoop")
    @MethodSource("standaloneToolCalls")
    void sixToolsExecuteThroughRegistryExecutorSecurityAuditAndTrace(
            String toolName,
            String rawArguments,
            String expectedContent) throws Exception {
        AgentTool tool = toolRegistry.find(toolName).orElseThrow();
        ToolDefinition definition = tool.definition();
        assertEquals(toolName, definition.name());
        assertArgumentsFollowRequiredSchema(definition, rawArguments);

        String taskId = "batch-1-" + toolName;
        String callId = "call-" + toolName;
        SecurityContext context = securityContextFactory.create(principal, toolName, taskId);
        MDC.put("taskId", taskId);
        MDC.put("turnId", "turn-1");
        MDC.put("llmCallNo", "1");

        ToolResult result = toolExecutor.execute(context, callId, toolName, rawArguments);

        assertTrue(result.success(), () -> toolName + " failed: " + result.toModelContent());
        assertTrue(result.content().contains(expectedContent));

        List<SecurityAuditEvent> requestEvents = auditLogger.eventsFor(context.requestId());
        assertTrue(requestEvents.stream().anyMatch(event ->
                event.stage() == SecurityAuditStage.TOOL_ENTRY
                        && event.outcome() == SecurityAuditOutcome.ALLOWED
                        && toolName.equals(event.toolName())));
        if (DATABASE_TOOLS.contains(toolName)) {
            assertTrue(requestEvents.stream().anyMatch(event ->
                    event.stage() == SecurityAuditStage.GATEWAY_DATABASE
                            && event.outcome() == SecurityAuditOutcome.ALLOWED));
            assertTrue(requestEvents.stream().anyMatch(event ->
                    event.stage() == SecurityAuditStage.GATEWAY_DATABASE_EXECUTION
                            && event.outcome() == SecurityAuditOutcome.ALLOWED));
            assertTrue(databaseBackends.invocationCount() > 0,
                    "数据库 Tool 必须到达 SecurityGateway 生成的批准执行计划");
        } else {
            assertEquals("load_skill", toolName);
            assertFalse(requestEvents.stream().anyMatch(event ->
                    event.stage() == SecurityAuditStage.GATEWAY_DATABASE));
            assertEquals(0, databaseBackends.invocationCount());
        }

        JsonNode trace = traceRecorder.traceFor(taskId);
        assertNotNull(trace);
        assertEquals(1, trace.path("recordCount").asInt());
        JsonNode record = trace.path("records").get(0);
        assertEquals(toolName, record.path("toolName").asText());
        assertEquals(callId, record.path("toolCallId").asText());
        assertEquals("success", record.path("status").asText());
    }

    @Test
    void unauthorizedPrincipalIsRejectedBeforeDatabaseExecutors() {
        SecurityContext context = securityContextFactory.create(
                SecurityTestSupport.principal("batch-1-unauthorized"),
                "list_tables",
                "batch-1-denied-principal");

        ToolResult result = toolExecutor.execute(context, "call-denied", "list_tables", "{}");

        assertEquals("SECURITY_PRINCIPAL_UNKNOWN", result.errorCode());
        assertEquals(0, databaseBackends.invocationCount());
        assertTrue(auditLogger.eventsFor(context.requestId()).stream().anyMatch(event ->
                event.stage() == SecurityAuditStage.TOOL_ENTRY
                        && event.outcome() == SecurityAuditOutcome.DENIED));
    }

    @Test
    void unknownToolIsRejectedBeforeDatabaseExecutors() {
        SecurityContext context = securityContextFactory.create(
                principal, "missing_tool", "batch-1-unknown-tool");

        ToolResult result = toolExecutor.execute(context, "call-unknown", "missing_tool", "{}");

        assertEquals("SECURITY_TOOL_UNKNOWN", result.errorCode());
        assertEquals(0, databaseBackends.invocationCount());
        assertTrue(auditLogger.eventsFor(context.requestId()).stream().anyMatch(event ->
                event.stage() == SecurityAuditStage.TOOL_ENTRY
                        && event.outcome() == SecurityAuditOutcome.DENIED));
    }

    @Test
    void invalidArgumentsAreRejectedBeforeSecurityGatewayDatabaseExecution() {
        String taskId = "batch-1-invalid-arguments";
        SecurityContext context = securityContextFactory.create(
                principal, "describe_table", taskId);
        MDC.put("taskId", taskId);

        ToolResult result = toolExecutor.execute(
                context,
                "call-invalid",
                "describe_table",
                "{\"table_name\":1}");

        assertEquals("INVALID_ARGUMENTS", result.errorCode());
        assertEquals(0, databaseBackends.invocationCount());
        assertTrue(auditLogger.eventsFor(context.requestId()).stream().anyMatch(event ->
                event.stage() == SecurityAuditStage.TOOL_ENTRY
                        && event.outcome() == SecurityAuditOutcome.ALLOWED));
        assertEquals("failure", traceRecorder.traceFor(taskId)
                .path("records").get(0).path("status").asText());
    }

    @Test
    void missingSecurityContextIsRejectedBeforeDatabaseExecutors() {
        String taskId = "batch-1-missing-context";
        MDC.put("taskId", taskId);

        ToolResult result = toolExecutor.execute(
                null, "call-no-context", "list_tables", "{}");

        assertEquals("SECURITY_CONTEXT_REQUIRED", result.errorCode());
        assertEquals(0, databaseBackends.invocationCount());
        assertTrue(auditLogger.events().stream().anyMatch(event ->
                event.stage() == SecurityAuditStage.TOOL_ENTRY
                        && event.outcome() == SecurityAuditOutcome.DENIED
                        && "SECURITY_CONTEXT_REQUIRED".equals(event.errorCode())));
        assertEquals("failure", traceRecorder.traceFor(taskId)
                .path("records").get(0).path("status").asText());
    }

    @Test
    void toolEntryAuditFailureFailsClosedBeforeSecurityGateway() {
        auditLogger.failOnAttempt(1);
        SecurityContext context = securityContextFactory.create(
                principal, "list_tables", "batch-1-entry-audit-failure");

        ToolResult result = toolExecutor.execute(
                context, "call-entry-audit", "list_tables", "{}");

        assertEquals("SECURITY_AUDIT_UNAVAILABLE", result.errorCode());
        assertEquals(0, databaseBackends.invocationCount());
    }

    @Test
    void gatewayAuditFailureFailsClosedBeforeDatabaseExecutor() {
        auditLogger.failOnAttempt(2);
        SecurityContext context = securityContextFactory.create(
                principal, "list_tables", "batch-1-gateway-audit-failure");

        ToolResult result = toolExecutor.execute(
                context, "call-gateway-audit", "list_tables", "{}");

        assertEquals("SECURITY_AUDIT_UNAVAILABLE", result.errorCode());
        assertEquals(0, databaseBackends.invocationCount());
        assertEquals(2, auditLogger.events().size(),
                "Gateway 执行前审计失败后不得执行数据库，但 Tool 层仍须记录最终失败完成事件");
        assertEquals("TOOL_ENTRY", auditLogger.events().get(0).stage().name());
        assertEquals("TOOL_COMPLETION", auditLogger.events().get(1).stage().name());
    }

    @Test
    void databaseToolBeansFailClosedWhenCalledWithoutToolExecutorContext() throws Exception {
        Map<String, String> arguments = Map.of(
                "list_tables", "{}",
                "describe_table", "{\"table_name\":\"orders\"}",
                "search_schema", "{\"keywords\":[\"订单\"]}",
                "sample_table_data", "{\"table_name\":\"orders\",\"limit\":2}",
                "execute_readonly_sql", "{\"sql\":\"SELECT COUNT(*) AS total FROM orders\"}");

        for (Map.Entry<String, String> entry : arguments.entrySet()) {
            AgentTool tool = toolRegistry.find(entry.getKey()).orElseThrow();
            ToolResult result = tool.execute(new ToolInvocation(
                    "direct-" + entry.getKey(),
                    entry.getKey(),
                    objectMapper.readTree(entry.getValue())));
            assertEquals("SECURITY_CONTEXT_REQUIRED", result.errorCode(), entry.getKey());
        }

        assertEquals(0, databaseBackends.invocationCount());
        assertTrue(auditLogger.events().isEmpty(),
                "直接调用数据库 Tool Bean 不得触发 Gateway 或伪造入口审计");
    }

    private void assertArgumentsFollowRequiredSchema(
            ToolDefinition definition,
            String rawArguments) throws Exception {
        JsonNode arguments = objectMapper.readTree(rawArguments);
        assertTrue(arguments.isObject());
        Object required = definition.parameters().get("required");
        if (required instanceof List<?> requiredNames) {
            requiredNames.stream()
                    .filter(String.class::isInstance)
                    .map(String.class::cast)
                    .forEach(name -> assertTrue(arguments.has(name),
                            () -> definition.name() + " missing required schema field " + name));
        }
    }

    private static Stream<Arguments> standaloneToolCalls() {
        return Stream.of(
                Arguments.of("list_tables", "{}", "orders"),
                Arguments.of("describe_table", "{\"table_name\":\"orders\"}", "amount"),
                Arguments.of("search_schema", "{\"keywords\":[\"订单\"]}", "match_count"),
                Arguments.of("sample_table_data",
                        "{\"table_name\":\"orders\",\"limit\":2}", "sample-marker"),
                Arguments.of("execute_readonly_sql",
                        "{\"sql\":\"SELECT COUNT(*) AS total FROM orders\"}", "sql-marker"),
                Arguments.of("load_skill", "{\"name\":\"data-analysis\"}", "Data Analysis"));
    }

    @Configuration(proxyBeanMethods = false)
    static class TestConfiguration {

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        ToolTraceRecorder toolTraceRecorder(ObjectMapper objectMapper) {
            return new ToolTraceRecorder(objectMapper);
        }

        @Bean
        RecordingSecurityAuditLogger securityAuditLogger() {
            return new RecordingSecurityAuditLogger();
        }

        @Bean
        RecordingDatabaseBackends recordingDatabaseBackends() {
            return new RecordingDatabaseBackends();
        }

        @Bean
        PolicyEngine policyEngine() {
            PolicySnapshot snapshot = SecurityTestSupport.snapshot(
                    "batch-1",
                    Map.of(
                            "list_tables", Set.of(
                                    OperationKind.TOOL_EXECUTE, OperationKind.METADATA_READ),
                            "describe_table", Set.of(
                                    OperationKind.TOOL_EXECUTE, OperationKind.METADATA_READ),
                            "search_schema", Set.of(
                                    OperationKind.TOOL_EXECUTE, OperationKind.METADATA_READ),
                            "sample_table_data", Set.of(
                                    OperationKind.TOOL_EXECUTE, OperationKind.SQL_QUERY),
                            "execute_readonly_sql", Set.of(
                                    OperationKind.TOOL_EXECUTE, OperationKind.SQL_QUERY),
                            "load_skill", Set.of(OperationKind.TOOL_EXECUTE)));
            return new PolicyEngine() {
                @Override
                public PolicySnapshot acquireSnapshot() {
                    return snapshot;
                }

                @Override
                public AuthorizationDecision authorizeDataSource(
                        SecurityContext context,
                        PolicySnapshot policySnapshot) {
                    if (!policySnapshot.knowsDataSource(context.dataSourceId())) {
                        return AuthorizationDecision.deny(SecurityErrorCode.DATASOURCE_UNKNOWN);
                    }
                    return policySnapshot.dataSourceAccess(context.dataSourceId()) == PolicyAccess.ALLOW
                            ? AuthorizationDecision.allow()
                            : AuthorizationDecision.deny(SecurityErrorCode.POLICY_DENIED);
                }
            };
        }

        @Bean
        ToolAuthorizer toolAuthorizer() {
            return new ExactToolAuthorizer();
        }

        @Bean
        SecurityContextFactory securityContextFactory() {
            return new SecurityContextFactory("default");
        }

        @Bean
        SensitiveFieldPolicy sensitiveFieldPolicy() {
            return new SensitiveFieldPolicy(new DatabaseToolProperties());
        }

        @Bean
        SecurityGateway securityGateway(
                PolicyEngine policyEngine,
                ToolAuthorizer toolAuthorizer,
                RecordingDatabaseBackends backends,
                RecordingSecurityAuditLogger auditLogger,
                SensitiveFieldPolicy sensitiveFieldPolicy) {
            return new DefaultSecurityGateway(
                    policyEngine,
                    toolAuthorizer,
                    dataSourceId -> "default".equals(dataSourceId),
                    new ReadonlySqlValidator(sensitiveFieldPolicy),
                    backends,
                    backends,
                    backends,
                    auditLogger,
                    new PythonAnalysisProperties(),
                    new ChartGenerationProperties());
        }

        @Bean
        SkillLoader skillLoader() {
            return new SkillLoader("skills");
        }

        @Bean
        ListTablesTool listTablesTool(SecurityGateway securityGateway) {
            return new ListTablesTool(securityGateway);
        }

        @Bean
        DescribeTableTool describeTableTool(SecurityGateway securityGateway) {
            return new DescribeTableTool(securityGateway);
        }

        @Bean
        SearchSchemaTool searchSchemaTool(SecurityGateway securityGateway) {
            return new SearchSchemaTool(securityGateway);
        }

        @Bean
        SampleTableDataTool sampleTableDataTool(SecurityGateway securityGateway) {
            return new SampleTableDataTool(securityGateway);
        }

        @Bean
        ExecuteReadonlySqlTool executeReadonlySqlTool(SecurityGateway securityGateway) {
            return new ExecuteReadonlySqlTool(securityGateway);
        }

        @Bean
        LoadSkillTool loadSkillTool(SkillLoader skillLoader) {
            return new LoadSkillTool(skillLoader);
        }

        @Bean
        ToolRegistry toolRegistry(List<AgentTool> tools) {
            return new ToolRegistry(tools);
        }

        @Bean
        ToolExecutor toolExecutor(
                ToolRegistry toolRegistry,
                ObjectMapper objectMapper,
                ToolTraceRecorder traceRecorder,
                PolicyEngine policyEngine,
                ToolAuthorizer toolAuthorizer,
                SecurityAuditLogger auditLogger) {
            return new ToolExecutor(
                    toolRegistry,
                    objectMapper,
                    traceRecorder,
                    policyEngine,
                    toolAuthorizer,
                    auditLogger);
        }
    }

    static final class RecordingSecurityAuditLogger implements SecurityAuditLogger {

        private final List<SecurityAuditEvent> events = new ArrayList<>();
        private final AtomicInteger attempts = new AtomicInteger();
        private volatile int failingAttempt = Integer.MAX_VALUE;

        @Override
        public synchronized void record(SecurityAuditEvent event) {
            int attempt = attempts.incrementAndGet();
            if (attempt == failingAttempt) {
                throw new IllegalStateException("batch-1 simulated audit failure");
            }
            events.add(event);
        }

        synchronized List<SecurityAuditEvent> events() {
            return List.copyOf(events);
        }

        synchronized List<SecurityAuditEvent> eventsFor(String requestId) {
            return events.stream()
                    .filter(event -> requestId.equals(event.requestId()))
                    .toList();
        }

        void failOnAttempt(int attempt) {
            failingAttempt = attempt;
        }

        synchronized void reset() {
            events.clear();
            attempts.set(0);
            failingAttempt = Integer.MAX_VALUE;
        }
    }

    static final class RecordingDatabaseBackends
            implements QueryExecutor, AnalysisQueryExecutor, MetadataExecutor {

        private final AtomicInteger invocationCount = new AtomicInteger();

        @Override
        public GatewayResult<TabularResult> execute(ApprovedQueryPlan plan) {
            invocationCount.incrementAndGet();
            if ("returned_rows".equals(plan.resultSpec().rowCountField())) {
                return GatewayResult.success(new TabularResult(
                        "{\"table_name\":\"orders\",\"returned_rows\":2,"
                                + "\"rows\":[{\"id\":1},{\"id\":2}],"
                                + "\"sample-marker\":true}"));
            }
            return GatewayResult.success(new TabularResult(
                    "{\"columns\":[{\"name\":\"total\"}],"
                            + "\"rows\":[{\"total\":2}],\"rowCount\":1,"
                            + "\"sql-marker\":true}"));
        }

        @Override
        public GatewayResult<AnalysisDataset> execute(ApprovedAnalysisQueryPlan plan) {
            invocationCount.incrementAndGet();
            return GatewayResult.success(new AnalysisDataset(
                    "{\"columns\":[],\"rows\":[],\"rowCount\":0}"
                            .getBytes(StandardCharsets.UTF_8),
                    0,
                    0));
        }

        @Override
        public GatewayResult<MetadataResult> execute(ApprovedMetadataPlan plan) {
            invocationCount.incrementAndGet();
            String json = switch (plan.request().type()) {
                case LIST_TABLES ->
                        "{\"tables\":[{\"name\":\"orders\"}],\"table_count\":1}";
                case DESCRIBE_TABLE ->
                        "{\"table_name\":\"orders\","
                                + "\"columns\":[{\"name\":\"amount\"}]}";
                case SEARCH_SCHEMA ->
                        "{\"match_count\":1,"
                                + "\"matches\":[{\"table_name\":\"orders\"}]}";
            };
            return GatewayResult.success(new MetadataResult(json));
        }

        @Override
        public GatewayResult<SampleQueryPreparation> prepareSample(ApprovedSamplePlan plan) {
            invocationCount.incrementAndGet();
            return GatewayResult.success(new SampleQueryPreparation(
                    plan.tableName(),
                    "SELECT id, amount FROM orders ORDER BY id LIMIT " + plan.limit(),
                    plan.limit(),
                    List.of()));
        }

        int invocationCount() {
            return invocationCount.get();
        }

        void reset() {
            invocationCount.set(0);
        }
    }
}
