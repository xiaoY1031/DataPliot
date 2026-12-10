package com.example.harness.security.gateway;

import com.example.harness.agent.AgentLoop;
import com.example.harness.agent.AgentRuntime;
import com.example.harness.context.ContextManager;
import com.example.harness.controller.ChatController;
import com.example.harness.llm.LlmClient;
import com.example.harness.llm.model.LlmMessage;
import com.example.harness.llm.model.LlmRequest;
import com.example.harness.llm.model.LlmResponse;
import com.example.harness.llm.model.LlmToolCall;
import com.example.harness.llm.model.LlmUsage;
import com.example.harness.security.AuthorizationDecision;
import com.example.harness.security.ExactToolAuthorizer;
import com.example.harness.security.OperationKind;
import com.example.harness.security.PolicyAccess;
import com.example.harness.security.PolicyEngine;
import com.example.harness.security.PolicySnapshot;
import com.example.harness.security.Principal;
import com.example.harness.security.SecurityAuditEvent;
import com.example.harness.security.SecurityAuditStage;
import com.example.harness.security.SecurityContextFactory;
import com.example.harness.security.SecurityErrorCode;
import com.example.harness.security.SecurityTestSupport;
import com.example.harness.skill.SkillLoader;
import com.example.harness.skill.LoadedSkill;
import com.example.harness.skill.SkillMetadata;
import com.example.harness.task.TaskState;
import com.example.harness.task.TaskStore;
import com.example.harness.tool.ChartGenerationProperties;
import com.example.harness.tool.DescribeTableTool;
import com.example.harness.tool.ExecuteReadonlySqlTool;
import com.example.harness.tool.ListTablesTool;
import com.example.harness.tool.PythonAnalysisProperties;
import com.example.harness.tool.ReadonlySqlValidator;
import com.example.harness.tool.SampleTableDataTool;
import com.example.harness.tool.SearchSchemaTool;
import com.example.harness.tool.SensitiveFieldPolicy;
import com.example.harness.tool.ToolExecutor;
import com.example.harness.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

class DatabaseAgentFullChainIntegrationTest {

    private static final String DATA_SOURCE_ID = "default";
    private static final Set<String> DATABASE_TOOLS = Set.of(
            "list_tables",
            "describe_table",
            "search_schema",
            "sample_table_data",
            "execute_readonly_sql");

    @Test
    void httpRequestTraversesAgentGatewayApprovedPlansAndReturnsFinalAnswer() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        Principal principal = SecurityTestSupport.principal();
        List<SecurityAuditEvent> auditEvents = new ArrayList<>();
        List<ApprovedMetadataPlan> metadataPlans = new ArrayList<>();
        List<ApprovedSamplePlan> samplePlans = new ArrayList<>();
        List<ApprovedQueryPlan> queryPlans = new ArrayList<>();

        PolicySnapshot snapshot = SecurityTestSupport.snapshot(
                "batch-7.1",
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
                                OperationKind.TOOL_EXECUTE, OperationKind.SQL_QUERY)));
        PolicyEngine policyEngine = policyEngine(snapshot);

        SensitiveFieldPolicy fieldPolicy = mock(SensitiveFieldPolicy.class);
        when(fieldPolicy.actionFor(anyString())).thenReturn(SensitiveFieldPolicy.Action.ALLOW);
        MetadataExecutor metadataExecutor = metadataExecutor(metadataPlans, samplePlans);
        QueryExecutor queryExecutor = plan -> {
            queryPlans.add(plan);
            if ("returned_rows".equals(plan.resultSpec().rowCountField())) {
                return GatewayResult.success(new TabularResult("""
                        {"table_name":"orders","returned_rows":2,
                         "rows":[{"id":1},{"id":2}],"sample-marker":true}
                        """.trim()));
            }
            return GatewayResult.success(new TabularResult("""
                    {"columns":[{"name":"total"}],"rows":[{"total":2}],
                     "rowCount":1,"sql-marker":true}
                    """.trim()));
        };
        DefaultSecurityGateway gateway = new DefaultSecurityGateway(
                policyEngine,
                new ExactToolAuthorizer(),
                dataSourceId -> DATA_SOURCE_ID.equals(dataSourceId),
                new ReadonlySqlValidator(fieldPolicy),
                queryExecutor,
                plan -> GatewayResult.failure("NOT_USED", "not used"),
                metadataExecutor,
                auditEvents::add,
                new PythonAnalysisProperties(),
                new ChartGenerationProperties());

        ToolRegistry toolRegistry = new ToolRegistry(List.of(
                new ListTablesTool(gateway),
                new DescribeTableTool(gateway),
                new SearchSchemaTool(gateway),
                new SampleTableDataTool(gateway),
                new ExecuteReadonlySqlTool(gateway)));
        ToolExecutor toolExecutor = new ToolExecutor(
                toolRegistry,
                objectMapper,
                null,
                policyEngine,
                new ExactToolAuthorizer(),
                auditEvents::add);
        TaskStore taskStore = new TaskStore();
        SkillLoader skillLoader = mock(SkillLoader.class);
        when(skillLoader.listMetadata()).thenReturn(List.of());
        when(skillLoader.load("database-exploration")).thenReturn(new LoadedSkill(
                new SkillMetadata("database-exploration", "数据库探索"),
                "先探索数据库结构，再根据证据回答。"));
        ContextManager contextManager = new ContextManager(
                taskStore,
                skillLoader,
                new ByteArrayResource("system prompt".getBytes(StandardCharsets.UTF_8)));
        AgentLoop agentLoop = new AgentLoop(
                scriptedLlm(),
                toolExecutor,
                toolRegistry,
                contextManager,
                new SecurityContextFactory(DATA_SOURCE_ID));
        AgentRuntime runtime = new AgentRuntime(agentLoop, taskStore);
        ChatController controller = new ChatController(runtime, () -> principal);
        MockMvc mvc = standaloneSetup(controller).build();

        MvcResult response = mvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"检查订单数据库并汇总结果\"}"))
                .andExpect(status().isOk())
                .andExpect(header().exists("X-Task-Id"))
                .andExpect(header().exists("X-Turn-Id"))
                .andExpect(jsonPath("$.answer").value("五个数据库工具均已完成，结果可继续用于回答。"))
                .andReturn();

        String taskId = response.getResponse().getHeader("X-Task-Id");
        TaskState task = taskStore.require(taskId, principal);
        assertEquals(2, task.modelRequestCount());
        assertEquals(5, task.toolCallCount());
        assertEquals(0, task.toolFailureCount());

        assertEquals(3, metadataPlans.size());
        assertEquals(Set.of(
                        MetadataRequest.Type.LIST_TABLES,
                        MetadataRequest.Type.DESCRIBE_TABLE,
                        MetadataRequest.Type.SEARCH_SCHEMA),
                metadataPlans.stream().map(plan -> plan.request().type()).collect(
                        java.util.stream.Collectors.toSet()));
        assertEquals(1, samplePlans.size());
        assertEquals("orders", samplePlans.get(0).tableName());
        assertEquals(2, samplePlans.get(0).limit());
        assertEquals(2, queryPlans.size());
        assertTrue(queryPlans.stream().allMatch(plan -> DATA_SOURCE_ID.equals(plan.dataSourceId())));
        assertTrue(queryPlans.stream().allMatch(plan ->
                "batch-7.1".equals(plan.policyVersion().value())));
        assertTrue(queryPlans.stream().anyMatch(plan -> plan.maxRows() == 100));
        assertTrue(queryPlans.stream().anyMatch(plan -> plan.maxRows() == 2));

        assertTrue(auditEvents.stream().anyMatch(event ->
                event.stage() == SecurityAuditStage.TOOL_ENTRY));
        assertTrue(auditEvents.stream().anyMatch(event ->
                event.stage() == SecurityAuditStage.GATEWAY_DATABASE));
        assertTrue(auditEvents.stream().allMatch(event -> taskId.equals(event.taskId())));
        assertTrue(auditEvents.stream()
                .map(SecurityAuditEvent::toolName)
                .filter(DATABASE_TOOLS::contains)
                .collect(java.util.stream.Collectors.toSet())
                .containsAll(DATABASE_TOOLS));
    }

    private PolicyEngine policyEngine(PolicySnapshot snapshot) {
        return new PolicyEngine() {
            @Override
            public PolicySnapshot acquireSnapshot() {
                return snapshot;
            }

            @Override
            public AuthorizationDecision authorizeDataSource(
                    com.example.harness.security.SecurityContext context,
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

    private MetadataExecutor metadataExecutor(
            List<ApprovedMetadataPlan> metadataPlans,
            List<ApprovedSamplePlan> samplePlans) {
        return new MetadataExecutor() {
            @Override
            public GatewayResult<MetadataResult> execute(ApprovedMetadataPlan plan) {
                metadataPlans.add(plan);
                String json = switch (plan.request().type()) {
                    case LIST_TABLES ->
                            "{\"tables\":[{\"name\":\"orders\"}],\"table_count\":1}";
                    case DESCRIBE_TABLE ->
                            "{\"table_name\":\"orders\",\"columns\":[{\"name\":\"amount\"}]}";
                    case SEARCH_SCHEMA ->
                            "{\"match_count\":1,\"matches\":[{\"table_name\":\"orders\"}]}";
                };
                return GatewayResult.success(new MetadataResult(json));
            }

            @Override
            public GatewayResult<SampleQueryPreparation> prepareSample(ApprovedSamplePlan plan) {
                samplePlans.add(plan);
                return GatewayResult.success(new SampleQueryPreparation(
                        "orders",
                        "SELECT id, amount FROM orders ORDER BY id LIMIT 2",
                        2,
                        List.of()));
            }
        };
    }

    private LlmClient scriptedLlm() {
        AtomicInteger calls = new AtomicInteger();
        return request -> switch (calls.incrementAndGet()) {
            case 1 -> firstToolResponse(request);
            case 2 -> finalResponse(request);
            default -> throw new AssertionError("Unexpected model request");
        };
    }

    private LlmResponse firstToolResponse(LlmRequest request) {
        assertEquals(DATABASE_TOOLS, request.toolDefinitions().stream()
                .map(definition -> definition.name())
                .collect(java.util.stream.Collectors.toSet()));
        return new LlmResponse(
                LlmMessage.assistant(null, List.of(
                        call("call-list", "list_tables", "{}"),
                        call("call-describe", "describe_table",
                                "{\"table_name\":\"orders\"}"),
                        call("call-search", "search_schema",
                                "{\"keywords\":[\"订单\"]}"),
                        call("call-sample", "sample_table_data",
                                "{\"table_name\":\"orders\",\"limit\":2}"),
                        call("call-sql", "execute_readonly_sql",
                                "{\"sql\":\"SELECT COUNT(*) AS total FROM orders\"}"))),
                "tool_calls",
                "mock-llm",
                new LlmUsage(10, 5, 15));
    }

    private LlmResponse finalResponse(LlmRequest request) {
        List<String> toolResults = request.messages().stream()
                .filter(message -> message.role() == LlmMessage.Role.TOOL)
                .map(LlmMessage::content)
                .toList();
        assertEquals(5, toolResults.size());
        String combined = String.join("\n", toolResults);
        assertTrue(combined.contains("orders"));
        assertTrue(combined.contains("amount"));
        assertTrue(combined.contains("match_count"));
        assertTrue(combined.contains("sample-marker"));
        assertTrue(combined.contains("sql-marker"));
        return new LlmResponse(
                LlmMessage.assistant(
                        "五个数据库工具均已完成，结果可继续用于回答。",
                        List.of()),
                "stop",
                "mock-llm",
                new LlmUsage(20, 8, 28));
    }

    private LlmToolCall call(String id, String name, String arguments) {
        return new LlmToolCall(id, "function", name, arguments);
    }
}
