package com.example.harness.experiment;

import com.example.harness.llm.OpenAiCompatibleLlmClient;
import com.example.harness.skill.LoadSkillTool;
import com.example.harness.skill.SkillLoader;
import com.example.harness.tool.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class DynamicToolUpdateTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final SkillLoader loader = new SkillLoader("skills");
    private final List<String> executed = new ArrayList<>();

    @Test
    void diagnosticCliRejectsAnyOtherGroupOrMultipleTrialsBeforeCredentials() {
        assertThrows(IllegalArgumentException.class, () -> ExperimentCli.main(new String[]{"--mode=real", "--authorized=true", "--run-id=diag", "--diagnostic=true", "--groups=B", "--cases=shop-count", "--repeats=1"}));
        assertThrows(IllegalArgumentException.class, () -> ExperimentCli.main(new String[]{"--mode=real", "--authorized=true", "--run-id=diag", "--diagnostic=true", "--groups=D", "--cases=shop-count", "--repeats=2"}));
    }

    @Test
    void loopbackComparisonRejectsOriginalLedgerBeforeCredentials() {
        assertThrows(IllegalArgumentException.class, () -> ExperimentCli.main(new String[]{"--mode=real", "--authorized=true", "--comparison=true", "--run-id=local", "--base-url=http://127.0.0.1:12345"}));
    }

    private ToolRegistry registry() {
        List<AgentTool> tools = new ArrayList<>();
        tools.add(new LoadSkillTool(loader));
        for (String name : AgentExecutionProfile.DATABASE_TOOLS) tools.add(new AgentTool() {
            public ToolDefinition definition() { return new ToolDefinition(name, "synthetic", Map.of("type", "object")); }
            public ToolResult execute(ToolInvocation invocation) { executed.add(name); return ToolResult.success("synthetic result"); }
        });
        return new ToolRegistry(tools);
    }

    @Test
    void syntheticSqlEvidenceDoesNotMakeContradictoryAnswerPass() throws Exception {
        List<AgentTool> registered = new ArrayList<>();
        registered.add(new LoadSkillTool(loader));
        for (String name : AgentExecutionProfile.DATABASE_TOOLS) registered.add(new AgentTool() {
            public ToolDefinition definition() { return new ToolDefinition(name, "synthetic", Map.of("type", "object")); }
            public ToolResult execute(ToolInvocation invocation) {
                assertEquals("execute_readonly_sql", name);
                return ToolResult.success("{\"groups\":[1,2,3,4,4,6],\"total_orders\":21,\"distinct_users\":12}");
            }
        });
        var registry = new ToolRegistry(registered);
        var profile = AgentExecutionProfile.forGroup("D");
        var requests = new ArrayList<com.example.harness.llm.model.LlmRequest>();
        com.example.harness.llm.LlmClient model = request -> {
            requests.add(request);
            int n = requests.size();
            if (n == 1 || n == 2) {
                String name = n == 1 ? "load_skill" : "execute_readonly_sql";
                String args = n == 1 ? "{\"name\":\"database-exploration\"}" : "{}";
                return new com.example.harness.llm.model.LlmResponse(com.example.harness.llm.model.LlmMessage.assistant("", List.of(new com.example.harness.llm.model.LlmToolCall("call-" + n, "function", name, args))), "tool_calls");
            }
            assertTrue(request.messages().stream().anyMatch(m -> m.content() != null && m.content().contains("\"distinct_users\":12")));
            return new com.example.harness.llm.model.LlmResponse(com.example.harness.llm.model.LlmMessage.assistant("合计 20 小于 12，但是 20 > 12。", List.of()), "stop");
        };
        var runtime = new ExperimentAgentRuntime(model, new ExperimentToolExecutor(new ToolExecutor(registry, mapper)), new ScopedToolSet(registry, profile), new SkillProvisioner(loader, Path.of("skills")), mapper);
        var result = runtime.run(profile, "system", "question");
        assertEquals(2, result.toolEvents().size());
        assertTrue(result.toolEvents().stream().allMatch(ExperimentAgentRuntime.ToolEvent::success));
        var gold = mapper.readTree("{\"status_counts\":[{\"status\":1,\"meaning\":\"未支付\",\"count\":1}]}");
        assertEquals("REVIEW_REQUIRED", new SkillAblationEvaluator().orderEvidenceStatus(result.answer(), gold));
    }

    @Test
    void gatedChangeIsSentOnceWithCompleteHistoryAndRealHttpSerialization() throws Exception {
        var registry = registry();
        var profile = AgentExecutionProfile.forGroup("D");
        var scope = new ScopedToolSet(registry, profile);
        var executor = new ExperimentToolExecutor(new ToolExecutor(registry, mapper));
        assertEquals(Set.of("load_skill"), scope.snapshot(Set.of()));
        for (String tool : AgentExecutionProfile.DATABASE_TOOLS)
            assertEquals("TOOL_NOT_AUTHORIZED", executor.execute(scope.snapshot(Set.of()), "forged", tool, "{}").errorCode());

        RestClient.Builder builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        List<JsonNode> bodies = new ArrayList<>();
        String[] names = {"load_skill", "list_tables", "describe_table", "execute_readonly_sql"};
        String[] args = {"{\"name\":\"database-exploration\"}", "{}", "{}", "{}"};
        for (int i = 0; i < 5; i++) {
            String response = i < 4 ? mapper.writeValueAsString(Map.of("choices", List.of(Map.of("message", Map.of(
                    "role", "assistant", "content", "", "reasoning_content", "reason-" + i,
                    "tool_calls", List.of(Map.of("id", "call-" + i, "type", "function", "function", Map.of("name", names[i], "arguments", args[i]))))))))
                    : "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"done\",\"reasoning_content\":\"final-reason\"}}]}";
            server.expect(requestTo("http://localhost:12345/chat/completions"))
                    .andExpect(request -> bodies.add(mapper.readTree(((MockClientHttpRequest) request).getBodyAsBytes())))
                    .andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
        }
        var client = new OpenAiCompatibleLlmClient("synthetic", "http://localhost:12345", "deepseek-flash", builder, true);
        var runtime = new ExperimentAgentRuntime(client, executor, scope, new SkillProvisioner(loader, Path.of("skills")), mapper);
        var result = runtime.run(profile, "system", "question");
        server.verify();
        assertEquals("done", result.answer());
        assertEquals("final-reason", result.responses().get(4).assistantMessage().reasoningContent());
        assertEquals(List.of("list_tables", "describe_table", "execute_readonly_sql"), executed);
        assertTrue(result.toolEvents().stream().allMatch(ExperimentAgentRuntime.ToolEvent::success));
        assertEquals(Set.of("load_skill"), toolNames(bodies.get(0)));
        Set<String> all = new HashSet<>(AgentExecutionProfile.DATABASE_TOOLS); all.add("load_skill");
        for (int i = 1; i < bodies.size(); i++) {
            assertEquals(all, toolNames(bodies.get(i)));
            JsonNode messages = bodies.get(i).path("messages");
            long notices = 0;
            for (JsonNode m : messages) if (m.path("content").asText().contains("本轮可用工具列表已更新")) notices++;
            assertEquals(1, notices);
            for (int j = 0; j < i; j++) {
                int assistant = 4 + j * 2 + (j > 0 ? 1 : 0);
                assertEquals("reason-" + j, messages.get(assistant).path("reasoning_content").asText());
                assertEquals("call-" + j, messages.get(assistant).path("tool_calls").get(0).path("id").asText());
                assertEquals("tool", messages.get(assistant + 1).path("role").asText());
                assertEquals("call-" + j, messages.get(assistant + 1).path("tool_call_id").asText());
            }
            assertEquals("system", messages.get(6).path("role").asText());
            for (String name : AgentExecutionProfile.DATABASE_TOOLS)
                assertTrue(messages.get(6).path("content").asText().contains(name));
        }
        for (JsonNode tool : bodies.get(1).path("tools")) {
            String name = tool.path("function").path("name").asText();
            var definition = registry.listDefinitions().stream().filter(d -> d.name().equals(name)).findFirst().orElseThrow();
            assertEquals(mapper.valueToTree(definition.parameters()), tool.path("function").path("parameters"));
            assertEquals(definition.description(), tool.path("function").path("description").asText());
        }
    }

    @Test
    void bIsUnchangedAndConsecutiveDTrialsStartClosed() {
        var registry = registry();
        for (String group : List.of("B", "D")) {
            var profile = AgentExecutionProfile.forGroup(group);
            var scope = new ScopedToolSet(registry, profile);
            var requests = new ArrayList<com.example.harness.llm.model.LlmRequest>();
            com.example.harness.llm.LlmClient model = request -> {
                requests.add(request);
                boolean first = requests.size() % 2 == 1;
                return first ? new com.example.harness.llm.model.LlmResponse(
                        com.example.harness.llm.model.LlmMessage.assistant("", List.of(new com.example.harness.llm.model.LlmToolCall("id", "function", group.equals("B") ? "list_tables" : "load_skill", group.equals("B") ? "{}" : "{\"name\":\"database-exploration\"}"))), "tool_calls")
                        : new com.example.harness.llm.model.LlmResponse(com.example.harness.llm.model.LlmMessage.assistant("done", List.of()), "stop");
            };
            var runtime = new ExperimentAgentRuntime(model, new ExperimentToolExecutor(new ToolExecutor(registry, mapper)), scope, new SkillProvisioner(loader, Path.of("skills")), mapper);
            runtime.run(profile, "system", "question"); runtime.run(profile, "system", "question");
            for (int index : List.of(0, 2)) {
                Set<String> names = new HashSet<>(); requests.get(index).toolDefinitions().forEach(t -> names.add(t.name()));
                if (group.equals("D")) assertEquals(Set.of("load_skill"), names);
                else { assertEquals(6, names.size()); assertTrue(names.containsAll(AgentExecutionProfile.DATABASE_TOOLS)); }
                assertFalse(requests.get(index).messages().stream().anyMatch(m -> m.content() != null && m.content().contains("本轮可用工具列表已更新")));
            }
            assertEquals(group.equals("D"), requests.get(1).messages().stream().anyMatch(m -> m.content() != null && m.content().contains("本轮可用工具列表已更新")));
        }
        assertEquals(List.of("list_tables", "list_tables"), executed);
    }

    private Set<String> toolNames(JsonNode body) {
        Set<String> names = new HashSet<>(); body.path("tools").forEach(t -> names.add(t.path("function").path("name").asText())); return names;
    }

    @Test
    void skillLoadedOnPenultimateRoundIsExposedOnLastRequest() {
        var registry = registry();
        var profile = AgentExecutionProfile.forGroup("D");
        var requests = new ArrayList<com.example.harness.llm.model.LlmRequest>();
        com.example.harness.llm.LlmClient model = request -> {
            requests.add(request);
            int n = requests.size();
            if (n == 15) return new com.example.harness.llm.model.LlmResponse(com.example.harness.llm.model.LlmMessage.assistant("done", List.of()), "stop");
            String name = n == 14 ? "load_skill" : "list_tables";
            String args = n == 14 ? "{\"name\":\"database-exploration\"}" : "{}";
            return new com.example.harness.llm.model.LlmResponse(com.example.harness.llm.model.LlmMessage.assistant("", List.of(new com.example.harness.llm.model.LlmToolCall("call-" + n, "function", name, args))), "tool_calls");
        };
        var runtime = new ExperimentAgentRuntime(model, new ExperimentToolExecutor(new ToolExecutor(registry, mapper)), new ScopedToolSet(registry, profile), new SkillProvisioner(loader, Path.of("skills")), mapper);
        var result = runtime.run("trial", profile, "system", "question", true);
        assertEquals(15, requests.size());
        assertTrue(requests.get(14).toolDefinitions().stream().map(ToolDefinition::name).toList().containsAll(AgentExecutionProfile.DATABASE_TOOLS));
        assertTrue(result.capability().updatedRequestSent());
        assertEquals(2, result.capability().capabilityVersionAfter());
    }

    @Test
    void correctionIsLimitedAndAcknowledgementRequiresActualCall() {
        for (boolean success : List.of(true, false)) {
            var registry = registry();
            var profile = AgentExecutionProfile.forGroup("D");
            var requests = new ArrayList<com.example.harness.llm.model.LlmRequest>();
            com.example.harness.llm.LlmClient model = request -> {
                requests.add(request);
                int n = requests.size();
                if (n == 1 || (success && n == 3)) {
                    String tool = n == 1 ? "load_skill" : "execute_readonly_sql";
                    String args = n == 1 ? "{\"name\":\"database-exploration\"}" : "{}";
                    return new com.example.harness.llm.model.LlmResponse(com.example.harness.llm.model.LlmMessage.assistant("", List.of(new com.example.harness.llm.model.LlmToolCall("call-" + n, "function", tool, args)), "reason-" + n), "tool_calls");
                }
                return new com.example.harness.llm.model.LlmResponse(com.example.harness.llm.model.LlmMessage.assistant(success && n > 3 ? "done" : "我没有数据库查询工具", List.of(), "reason-final"), "stop");
            };
            var runtime = new ExperimentAgentRuntime(model, new ExperimentToolExecutor(new ToolExecutor(registry, mapper)), new ScopedToolSet(registry, profile), new SkillProvisioner(loader, Path.of("skills")), mapper);
            var result = runtime.run("trial", profile, "system", "question", true);
            assertEquals(success ? 4 : 3, requests.size());
            assertEquals(2, result.capability().capabilityVersionAfter());
            assertEquals(5, result.capability().newlyEnabledTools().size());
            assertTrue(result.capability().updatedRequestSent());
            assertTrue(result.capability().correctionTriggered());
            assertEquals(success, result.capability().toolsAcknowledged());
            assertEquals(success, result.capability().correctionSucceeded());
            assertEquals(success, result.capability().sqlExecuted());
            assertTrue(requests.get(1).messages().stream().anyMatch(m -> m.content() != null && m.content().contains("\"capability_version\":2")));
        }
    }
}
