package com.example.harness.experiment;

import com.example.harness.llm.LlmClient;
import com.example.harness.llm.model.*;
import com.example.harness.skill.LoadSkillTool;
import com.example.harness.skill.SkillLoader;
import com.example.harness.tool.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class ExperimentIsolationTest {
    @Test
    void gateUsesRequestSnapshotAndLoadsOnlyForThisTrial() {
        var loader = new SkillLoader("skills");
        List<AgentTool> registered = new ArrayList<>();
        registered.add(new LoadSkillTool(loader));
        AtomicInteger dbCalls = new AtomicInteger();
        for (String name : AgentExecutionProfile.DATABASE_TOOLS) registered.add(new AgentTool() {
            public ToolDefinition definition() { return new ToolDefinition(name, "synthetic", Map.of("type", "object")); }
            public ToolResult execute(ToolInvocation invocation) { dbCalls.incrementAndGet(); return ToolResult.success("synthetic"); }
        });
        var registry = new ToolRegistry(registered);
        var profile = AgentExecutionProfile.forGroup("D");
        var scope = new ScopedToolSet(registry, profile);
        var captured = new ArrayList<LlmRequest>();
        LlmClient model = request -> {
            captured.add(request);
            if (captured.size() == 1) return response(List.of(call("1", "load_skill", "{\"name\":\"database-exploration\"}"), call("2", "list_tables", "{}")));
            if (captured.size() == 2) return response(List.of(call("3", "list_tables", "{}")));
            return new LlmResponse(LlmMessage.assistant("done", List.of()), "stop");
        };
        var executor = new ExperimentToolExecutor(new ToolExecutor(registry, new ObjectMapper()));
        var runtime = new ExperimentAgentRuntime(model, executor, scope, new SkillProvisioner(loader, Path.of("skills")), new ObjectMapper());
        var result = runtime.run(profile, "system", "question");
        assertEquals("TOOL_NOT_AUTHORIZED", result.toolEvents().get(1).errorCode());
        assertTrue(result.toolEvents().get(2).success());
        assertEquals(1, dbCalls.get());
        assertFalse(captured.get(0).toolDefinitions().stream().anyMatch(t -> t.name().equals("list_tables")));
        assertTrue(captured.get(1).toolDefinitions().stream().anyMatch(t -> t.name().equals("list_tables")));
        var messages = captured.get(1).messages();
        assertEquals("1", messages.get(5).toolCallId());
        assertEquals("2", messages.get(6).toolCallId());
        assertEquals(LlmMessage.Role.SYSTEM, messages.get(7).role());
        assertTrue(messages.get(7).content().contains("本轮可用工具列表已更新"));
        assertEquals(Set.of("load_skill"), scope.snapshot(Set.of()));
        assertFalse(executor.execute(scope.snapshot(Set.of()), "4", "execute_readonly_sql", "{}").success());
    }

    @Test
    void configurationsAreIsolatedAndPreloadingIsExplicit() {
        var provisioner = new SkillProvisioner(new SkillLoader("skills"), Path.of("skills"));
        var aSkills = new ArrayList<SkillProvisioner.ProvisionedSkill>();
        var a = provisioner.initialMessages(AgentExecutionProfile.forGroup("A"), "system", "question", aSkills);
        var cSkills = new ArrayList<SkillProvisioner.ProvisionedSkill>();
        var c = provisioner.initialMessages(AgentExecutionProfile.forGroup("C"), "system", "question", cSkills);
        assertEquals(3, a.size());
        assertTrue(aSkills.isEmpty());
        assertEquals(1, cSkills.size());
        assertEquals("PRELOADED", cSkills.get(0).source());
        assertTrue(c.stream().anyMatch(m -> m.content().contains(cSkills.get(0).instructions())));
        assertEquals(64, cSkills.get(0).fileSha256().length());
    }

    @Test
    void failedLoadDoesNotOpenGateAndSchemaIsStable() {
        var loader = new SkillLoader("skills");
        List<AgentTool> registered = new ArrayList<>();
        registered.add(new LoadSkillTool(loader));
        for (String name : AgentExecutionProfile.DATABASE_TOOLS) registered.add(new AgentTool() {
            public ToolDefinition definition() { return new ToolDefinition(name, "synthetic", Map.of("type", "object")); }
            public ToolResult execute(ToolInvocation invocation) { fail("unauthorized database call"); return null; }
        });
        var registry = new ToolRegistry(registered);
        var b = new ScopedToolSet(registry, AgentExecutionProfile.forGroup("B"));
        var c = new ScopedToolSet(registry, AgentExecutionProfile.forGroup("C"));
        assertEquals(b.definitions(b.snapshot(Set.of())), c.definitions(c.snapshot(Set.of("database-exploration"))));
        var scope = new ScopedToolSet(registry, AgentExecutionProfile.forGroup("D"));
        var requests = new ArrayList<LlmRequest>();
        LlmClient model = request -> {
            requests.add(request);
            return requests.size() == 1 ? response(List.of(call("bad", "load_skill", "{\"name\":\"missing\"}")))
                    : new LlmResponse(LlmMessage.assistant("done", List.of()), "stop");
        };
        var runtime = new ExperimentAgentRuntime(model, new ExperimentToolExecutor(new ToolExecutor(registry, new ObjectMapper())),
                scope, new SkillProvisioner(loader, Path.of("skills")), new ObjectMapper());
        var result = runtime.run(AgentExecutionProfile.forGroup("D"), "system", "question");
        assertFalse(result.toolEvents().get(0).success());
        assertTrue(result.skillEvents().stream().anyMatch(e -> e.eventType().equals("FAILED")));
        assertEquals(Set.of("load_skill"), requests.get(1).toolDefinitions().stream().map(ToolDefinition::name).collect(java.util.stream.Collectors.toSet()));
        assertFalse(requests.get(1).messages().stream().anyMatch(m -> m.content() != null && m.content().contains("本轮可用工具列表已更新")));
    }

    private LlmResponse response(List<LlmToolCall> calls) { return new LlmResponse(LlmMessage.assistant(null, calls), "tool_calls"); }
    private LlmToolCall call(String id, String name, String args) { return new LlmToolCall(id, "function", name, args); }
}
