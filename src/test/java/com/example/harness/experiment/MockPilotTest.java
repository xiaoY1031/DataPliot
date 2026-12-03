package com.example.harness.experiment;

import com.example.harness.llm.OpenAiCompatibleLlmClient;
import com.example.harness.skill.LoadSkillTool;
import com.example.harness.skill.SkillLoader;
import com.example.harness.tool.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class MockPilotTest {
    @Test
    void fortyTrialsExecuteActualMultiRoundToolCalls(@TempDir Path directory) throws Exception {
        var mapper = new ObjectMapper();
        var loader = new SkillLoader("skills");
        var tools = new ArrayList<AgentTool>();
        tools.add(new LoadSkillTool(loader));
        AtomicInteger databaseCalls = new AtomicInteger();
        for (String name : AgentExecutionProfile.DATABASE_TOOLS) tools.add(new AgentTool() {
            public ToolDefinition definition() { return new ToolDefinition(name, "synthetic database tool", Map.of("type", "object")); }
            public ToolResult execute(ToolInvocation i) { databaseCalls.incrementAndGet(); return ToolResult.success("synthetic database result"); }
        });
        var registry = new ToolRegistry(tools);
        var executor = new ExperimentToolExecutor(new ToolExecutor(registry, mapper));
        var provisioner = new SkillProvisioner(loader, Path.of("skills"));
        var store = new ExperimentResultStore(directory, mapper);
        var schedule = new ExperimentRunner().schedule("mock-pilot", List.of("shop-count", "order-status-october-2026"), 5, 42, List.of("A", "B", "C", "D"));
        for (var trial : schedule) {
            assertEquals(ExperimentResultStore.State.NOT_STARTED, store.state(trial.trialId()));
            store.markStarted(trial.trialId());
            var recorder = new LlmExchangeRecorder();
            var builder = RestClient.builder().requestInterceptor(recorder);
            var server = MockRestServiceServer.bindTo(builder).build();
            boolean progressive = trial.group().equals("B") || trial.group().equals("D");
            if (progressive) server.expect(request -> {}).andRespond(withSuccess(call("load_skill", "{\\\"name\\\":\\\"database-exploration\\\"}", "load"), MediaType.APPLICATION_JSON));
            server.expect(request -> {}).andRespond(withSuccess(call("list_tables", "{}", "db"), MediaType.APPLICATION_JSON));
            server.expect(request -> {}).andRespond(withSuccess("{\"model\":\"mock\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"synthetic answer\"}}]}", MediaType.APPLICATION_JSON));
            var client = new OpenAiCompatibleLlmClient("synthetic", "https://example.test", "mock", builder);
            var profile = AgentExecutionProfile.forGroup(trial.group());
            var runtime = new ExperimentAgentRuntime(client, executor, new ScopedToolSet(registry, profile), provisioner, mapper);
            var result = runtime.run(profile, "system", "synthetic " + trial.caseId());
            assertEquals("synthetic answer", result.answer());
            assertTrue(result.toolEvents().stream().anyMatch(e -> e.name().equals("list_tables") && e.success()));
            assertEquals(progressive ? 3 : 2, recorder.exchanges().size());
            server.verify();
            store.complete(trial.trialId(), Map.of("trialId", trial.trialId(), "status", "COMPLETED"));
            assertEquals(ExperimentResultStore.State.COMPLETED, store.state(trial.trialId()));
        }
        assertEquals(40, databaseCalls.get());
        assertEquals(40, schedule.stream().filter(t -> {
            try { return store.state(t.trialId()) == ExperimentResultStore.State.COMPLETED; }
            catch (Exception e) { throw new RuntimeException(e); }
        }).count());
    }

    private String call(String tool, String arguments, String id) {
        return "{\"model\":\"mock\",\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"" + id + "\",\"type\":\"function\",\"function\":{\"name\":\"" + tool + "\",\"arguments\":\"" + arguments + "\"}}]}}]}";
    }
}
