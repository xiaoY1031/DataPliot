package com.example.harness.agent;

import com.example.harness.context.ContextManager;
import com.example.harness.llm.LlmClient;
import com.example.harness.llm.model.LlmMessage;
import com.example.harness.llm.model.LlmRequest;
import com.example.harness.llm.model.LlmResponse;
import com.example.harness.llm.model.LlmToolCall;
import com.example.harness.llm.model.LlmUsage;
import com.example.harness.skill.SkillLoader;
import com.example.harness.security.Principal;
import com.example.harness.security.SecurityContext;
import com.example.harness.security.SecurityContextFactory;
import com.example.harness.task.TaskState;
import com.example.harness.task.TaskStore;
import com.example.harness.task.SkillStrategy;
import com.example.harness.tool.AgentTool;
import com.example.harness.tool.ToolDefinition;
import com.example.harness.tool.ToolExecutor;
import com.example.harness.tool.ToolRegistry;
import com.example.harness.tool.ToolResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ByteArrayResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static com.example.harness.security.SecurityTestSupport.principal;

class AgentLoopTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void savesFinalAssistantAnswerAndUsesSystemContext() {
        Fixture fixture = fixture();
        when(fixture.client.complete(any())).thenAnswer(invocation -> {
            LlmRequest request = invocation.getArgument(0);
            assertEquals(LlmMessage.Role.SYSTEM, request.messages().get(0).role());
            assertEquals("当前任务目标：你好", request.messages().get(1).content());
            assertEquals(LlmMessage.Role.USER, request.messages().get(2).role());
            return response("你好");
        });

        assertEquals("你好", fixture.loop.run(fixture.principal, fixture.task, "你好"));
        assertEquals(2, fixture.task.conversationHistory().size());
        assertEquals(LlmMessage.Role.ASSISTANT,
                fixture.task.conversationHistory().get(1).role());
        assertEquals(1, fixture.task.turnCount());
        assertEquals(1, fixture.task.modelRequestCount());
    }

    @Test
    void reusesCompleteConversationHistoryOnSecondTurn() {
        Fixture fixture = fixture("第一轮问题");
        AtomicInteger requestCount = new AtomicInteger();
        when(fixture.client.complete(any())).thenAnswer(invocation -> {
            LlmRequest request = invocation.getArgument(0);
            if (requestCount.getAndIncrement() == 0) {
                assertEquals(3, request.messages().size());
                return response("第一轮回答");
            }
            assertEquals(5, request.messages().size());
            assertEquals("第一轮问题", request.messages().get(2).content());
            assertEquals("第一轮回答", request.messages().get(3).content());
            assertEquals("第二轮问题", request.messages().get(4).content());
            return response("第二轮回答");
        });

        assertEquals("第一轮回答", fixture.loop.run(fixture.principal, fixture.task, "第一轮问题"));
        assertEquals("第二轮回答", fixture.loop.run(fixture.principal, fixture.task, "第二轮问题"));
        assertEquals(4, fixture.task.conversationHistory().size());
        assertEquals(2, fixture.task.turnCount());
        assertEquals(2, fixture.task.modelRequestCount());
    }

    @Test
    void preservesMultipleToolCallsAndMatchingResultsAcrossRequests() {
        Fixture fixture = fixture("查看项目和目录");
        AtomicInteger requestCount = new AtomicInteger();
        when(fixture.client.complete(any())).thenAnswer(invocation -> {
            LlmRequest request = invocation.getArgument(0);
            if (requestCount.getAndIncrement() == 0) {
                return new LlmResponse(LlmMessage.assistant(null, List.of(
                        new LlmToolCall("call_1", "function", "list_tables", "{}"),
                        new LlmToolCall("call_2", "function", "describe_table",
                                "{\"table_name\":\"orders\"}"))),
                        "tool_calls");
            }
            assertEquals(6, request.messages().size());
            assertEquals("call_1", request.messages().get(4).toolCallId());
            assertEquals("call_2", request.messages().get(5).toolCallId());
            return response("完成");
        });
        when(fixture.executor.execute(any(SecurityContext.class), eq("call_1"), eq("list_tables"), eq("{}")))
                .thenReturn(ToolResult.success("项目信息"));
        when(fixture.executor.execute(any(SecurityContext.class), eq("call_2"), eq("describe_table"),
                eq("{\"table_name\":\"orders\"}")))
                .thenReturn(ToolResult.success("目录信息"));

        assertEquals("完成", fixture.loop.run(fixture.principal, fixture.task, "查看项目和目录"));
        assertEquals(5, fixture.task.conversationHistory().size());
        assertEquals(2, fixture.task.toolCallCount());
        assertEquals(2, fixture.task.modelRequestCount());
    }

    @Test
    void returnsToolErrorsToContextAndContinues() {
        Fixture fixture = fixture("错误工具");
        when(fixture.client.complete(any()))
                .thenReturn(new LlmResponse(LlmMessage.assistant(null, List.of(
                        new LlmToolCall("call_unknown", "function", "missing_tool", "{}"))),
                        "tool_calls"))
                .thenAnswer(invocation -> {
                    LlmRequest request = invocation.getArgument(0);
                    assertThat(request.messages().get(4).content(), containsString("UNKNOWN_TOOL"));
                    return response("已处理错误");
                });
        when(fixture.executor.execute(any(SecurityContext.class), eq("call_unknown"), eq("missing_tool"), eq("{}")))
                .thenReturn(ToolResult.failure("UNKNOWN_TOOL", "不支持的工具"));

        assertEquals("已处理错误", fixture.loop.run(fixture.principal, fixture.task, "错误工具"));
    }

    @Test
    void recordsTokenUsageAndToolFailures() {
        Fixture fixture = fixture("统计指标");
        when(fixture.client.complete(any()))
                .thenReturn(new LlmResponse(
                        LlmMessage.assistant(null, List.of(
                                new LlmToolCall("call_failed", "function", "missing_tool", "{}"))),
                        "tool_calls",
                        "test-model",
                        new LlmUsage(100, 10, 110)))
                .thenReturn(new LlmResponse(
                        LlmMessage.assistant("完成", List.of()),
                        "stop",
                        "test-model",
                        new LlmUsage(200, 20, 220)));
        when(fixture.executor.execute(any(SecurityContext.class), eq("call_failed"), eq("missing_tool"), eq("{}")))
                .thenReturn(ToolResult.failure("UNKNOWN_TOOL", "不支持的工具"));

        assertEquals("完成", fixture.loop.run(fixture.principal, fixture.task, "统计指标"));
        assertEquals(2, fixture.task.modelRequestCount());
        assertEquals(1, fixture.task.toolCallCount());
        assertEquals(1, fixture.task.toolFailureCount());
        assertEquals(300, fixture.task.promptTokenCount());
        assertEquals(30, fixture.task.completionTokenCount());
        assertEquals(330, fixture.task.totalTokenCount());
        assertEquals(2, fixture.task.modelUsageReportCount());
    }

    @Test
    void failsImmediatelyWhenLlmRequestThrowsWithoutRetryingOrExecutingTools() {
        Fixture fixture = fixture("模型异常");
        when(fixture.client.complete(any())).thenThrow(
                new IllegalStateException("upstream password=secret"));

        var error = assertThrows(IllegalStateException.class,
                () -> fixture.loop.run(fixture.principal, fixture.task, "模型异常"));

        assertEquals("upstream password=secret", error.getMessage());
        assertEquals(1, fixture.task.modelRequestCount());
        verify(fixture.client, times(1)).complete(any());
        verify(fixture.executor, never()).execute(
                any(SecurityContext.class), any(), any(), any());
    }

    @Test
    void rejectsBlankFinalContentWithoutRetrying() {
        Fixture fixture = fixture("空回答");
        when(fixture.client.complete(any())).thenReturn(response("  "));

        var error = assertThrows(IllegalStateException.class,
                () -> fixture.loop.run(fixture.principal, fixture.task, "空回答"));

        assertEquals("模型 API 没有返回有效回答", error.getMessage());
        assertEquals(1, fixture.task.modelRequestCount());
        verify(fixture.client, times(1)).complete(any());
    }

    @Test
    void rejectsNullLlmResponseWithoutRetrying() {
        Fixture fixture = fixture("空响应");
        when(fixture.client.complete(any())).thenReturn(null);

        var error = assertThrows(IllegalStateException.class,
                () -> fixture.loop.run(fixture.principal, fixture.task, "空响应"));

        assertEquals("模型 API 没有返回有效回答", error.getMessage());
        assertEquals(1, fixture.task.modelRequestCount());
        verify(fixture.client, times(1)).complete(any());
    }

    @Test
    void noSkillTaskNeitherExposesNorExecutesLoadSkill() {
        TaskStore store = new TaskStore();
        ContextManager contextManager = new ContextManager(
                store,
                emptySkillLoader(),
                new ByteArrayResource("系统提示".getBytes(StandardCharsets.UTF_8)));
        LlmClient client = mock(LlmClient.class);
        ToolExecutor executor = mock(ToolExecutor.class);
        AgentTool loadSkill = mock(AgentTool.class);
        when(loadSkill.definition()).thenReturn(new ToolDefinition(
                "load_skill", "加载 Skill", Map.of("type", "object")));
        Principal principal = principal();
        TaskState task = store.create(principal, "固定计数", SkillStrategy.NO_SKILL);
        AgentLoop loop = new AgentLoop(
                client,
                executor,
                new ToolRegistry(List.of(fixtureTool(), loadSkill)),
                contextManager,
                new SecurityContextFactory("default"));
        AtomicInteger calls = new AtomicInteger();
        when(client.complete(any())).thenAnswer(invocation -> {
            LlmRequest request = invocation.getArgument(0);
            if (calls.getAndIncrement() == 0) {
                assertTrue(request.toolDefinitions().stream()
                        .noneMatch(tool -> "load_skill".equals(tool.name())));
                return new LlmResponse(
                        LlmMessage.assistant(null, List.of(new LlmToolCall(
                                "call_skill",
                                "function",
                                "load_skill",
                                "{\"name\":\"database-exploration\"}"))),
                        "tool_calls");
            }
            assertTrue(request.messages().stream()
                    .anyMatch(message -> message.role() == LlmMessage.Role.TOOL
                            && message.content().contains("TOOL_NOT_AVAILABLE")));
            return response("已拒绝未授权工具");
        });

        assertEquals("已拒绝未授权工具", loop.run(principal, task, "固定计数"));
        assertEquals(1, task.toolFailureCount());
        verify(executor, never()).execute(
                any(SecurityContext.class),
                eq("call_skill"),
                eq("load_skill"),
                any());
    }

    @Test
    void preloadedTaskTreatsLoadingDatabaseExplorationAgainAsIdempotent() throws IOException {
        Path skillsRoot = Files.createDirectory(
                temporaryDirectory.resolve("preloaded-skills"));
        Path skillDirectory = Files.createDirectory(
                skillsRoot.resolve("database-exploration"));
        Files.writeString(skillDirectory.resolve("SKILL.md"), """
                ---
                name: database-exploration
                description: 探索数据库
                ---
                预加载 Skill 正文
                """);
        TaskStore store = new TaskStore();
        ContextManager contextManager = new ContextManager(
                store,
                new SkillLoader(skillsRoot.toString()),
                new ByteArrayResource("系统提示".getBytes(StandardCharsets.UTF_8)));
        LlmClient client = mock(LlmClient.class);
        ToolExecutor executor = mock(ToolExecutor.class);
        AgentTool loadSkill = mock(AgentTool.class);
        when(loadSkill.definition()).thenReturn(new ToolDefinition(
                "load_skill", "加载 Skill", Map.of("type", "object")));
        Principal principal = principal();
        TaskState task = store.create(principal, "探索数据库", SkillStrategy.PRELOADED);
        AgentLoop loop = new AgentLoop(
                client,
                executor,
                new ToolRegistry(List.of(fixtureTool(), loadSkill)),
                contextManager,
                new SecurityContextFactory("default"));
        AtomicInteger calls = new AtomicInteger();
        when(client.complete(any())).thenAnswer(invocation -> {
            LlmRequest request = invocation.getArgument(0);
            if (calls.getAndIncrement() == 0) {
                assertTrue(request.toolDefinitions().stream()
                        .anyMatch(tool -> "load_skill".equals(tool.name())));
                return new LlmResponse(
                        LlmMessage.assistant(null, List.of(new LlmToolCall(
                                "call_skill",
                                "function",
                                "load_skill",
                                "{\"name\":\"database-exploration\"}"))),
                        "tool_calls");
            }
            assertTrue(request.messages().stream()
                    .anyMatch(message -> message.role() == LlmMessage.Role.TOOL
                            && message.content().contains("已在当前 Task 预加载")));
            return response("继续完成分析");
        });

        assertEquals("继续完成分析", loop.run(principal, task, "探索数据库"));
        verify(executor, never()).execute(
                any(SecurityContext.class),
                eq("call_skill"),
                eq("load_skill"),
                any());
    }

    @Test
    void entersFinalizationAfterTenRequestsAndCanReturnAnswer() {
        Fixture fixture = fixture("循环任务");
        AtomicInteger requestCount = new AtomicInteger();
        when(fixture.client.complete(any())).thenAnswer(invocation -> {
            LlmRequest request = invocation.getArgument(0);
            int callNo = requestCount.incrementAndGet();
            if (callNo <= 10) {
                return toolCallResponse();
            }
            assertEquals(1, request.toolDefinitions().size());
            assertThat(finalizationInstruction(request),
                    containsString("最多还剩 5 次模型调用"));
            return response("基于已有结果完成");
        });
        when(fixture.executor.execute(any(SecurityContext.class), eq("call_1"), eq("list_tables"), eq("{}")))
                .thenReturn(ToolResult.success("项目信息"));

        assertEquals("基于已有结果完成", fixture.loop.run(fixture.principal, fixture.task, "循环任务"));
        assertEquals(11, fixture.task.modelRequestCount());
        verify(fixture.client, times(11)).complete(any());
        verify(fixture.executor, times(10))
                .execute(any(SecurityContext.class), eq("call_1"), eq("list_tables"), eq("{}"));
    }

    @Test
    void forcesFifteenthRequestToReturnWithoutTools() {
        Fixture fixture = fixture("循环任务");
        AtomicInteger requestCount = new AtomicInteger();
        when(fixture.client.complete(any())).thenAnswer(invocation -> {
            LlmRequest request = invocation.getArgument(0);
            int callNo = requestCount.incrementAndGet();
            if (callNo < 15) {
                return toolCallResponse();
            }
            assertEquals(List.of(), request.toolDefinitions());
            assertThat(finalizationInstruction(request),
                    containsString("不得调用任何工具"));
            return response("最终收尾答案");
        });
        when(fixture.executor.execute(any(SecurityContext.class), eq("call_1"), eq("list_tables"), eq("{}")))
                .thenReturn(ToolResult.success("项目信息"));

        assertEquals("最终收尾答案", fixture.loop.run(fixture.principal, fixture.task, "循环任务"));
        assertEquals(15, fixture.task.modelRequestCount());
        verify(fixture.client, times(15)).complete(any());
        verify(fixture.executor, times(14))
                .execute(any(SecurityContext.class), eq("call_1"), eq("list_tables"), eq("{}"));
    }

    @Test
    void stopsContinuousInvalidToolCallsAtForcedFinalization() {
        Fixture fixture = fixture("循环任务");
        when(fixture.client.complete(any())).thenReturn(toolCallResponse());
        when(fixture.executor.execute(any(SecurityContext.class), eq("call_1"), eq("list_tables"), eq("{}")))
                .thenReturn(ToolResult.failure("INVALID_ARGUMENTS", "参数无效"));

        var error = assertThrows(IllegalStateException.class,
                () -> fixture.loop.run(fixture.principal, fixture.task, "循环任务"));

        assertEquals("模型在最终收尾调用中仍请求工具，未能生成最终答案", error.getMessage());
        assertEquals(15, fixture.task.modelRequestCount());
        assertEquals(14, fixture.task.toolFailureCount());
        verify(fixture.client, times(15)).complete(any());
        verify(fixture.executor, times(14))
                .execute(any(SecurityContext.class), eq("call_1"), eq("list_tables"), eq("{}"));
    }

    private Fixture fixture() {
        return fixture("你好");
    }

    private Fixture fixture(String goal) {
        TaskStore store = new TaskStore();
        ContextManager contextManager = new ContextManager(
                store,
                emptySkillLoader(),
                new ByteArrayResource("系统提示".getBytes(StandardCharsets.UTF_8)));
        LlmClient client = mock(LlmClient.class);
        ToolExecutor executor = mock(ToolExecutor.class);
        Principal principal = principal();
        AgentLoop loop = new AgentLoop(
                client,
                executor,
                new ToolRegistry(List.of(fixtureTool())),
                contextManager,
                new SecurityContextFactory("default"));
        return new Fixture(loop, client, executor, principal, store.create(principal, goal));
    }

    private SkillLoader emptySkillLoader() {
        try {
            Path root = Files.createDirectory(
                    temporaryDirectory.resolve("skills-" + System.nanoTime()));
            return new SkillLoader(root.toString());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private AgentTool fixtureTool() {
        AgentTool tool = mock(AgentTool.class);
        when(tool.definition()).thenReturn(new ToolDefinition(
                "list_tables", "测试工具", Map.of("type", "object")));
        return tool;
    }

    private LlmResponse response(String content) {
        return new LlmResponse(LlmMessage.assistant(content, List.of()), "stop");
    }

    private LlmResponse toolCallResponse() {
        return new LlmResponse(
                LlmMessage.assistant(null, List.of(
                        new LlmToolCall("call_1", "function", "list_tables", "{}"))),
                "tool_calls");
    }

    private String finalizationInstruction(LlmRequest request) {
        return request.messages().stream()
                .filter(message -> message.role() == LlmMessage.Role.SYSTEM)
                .map(LlmMessage::content)
                .filter(content -> content != null
                        && (content.contains("收尾阶段") || content.contains("最后一次模型调用")))
                .findFirst()
                .orElseThrow();
    }

    private record Fixture(
            AgentLoop loop,
            LlmClient client,
            ToolExecutor executor,
            Principal principal,
            TaskState task) {
    }
}
