package com.example.harness.tool;

import com.example.harness.security.SecurityAuditEvent;
import com.example.harness.security.SecurityAuditLogger;
import com.example.harness.security.SecurityAuditOutcome;
import com.example.harness.security.SecurityAuditStage;
import com.example.harness.security.SecurityContext;
import com.example.harness.security.SecurityTestSupport;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolExecutorCompletionAuditTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void successfulToolWritesOneCorrelatedCompletionEvent() {
        RecordingAuditLogger audit = new RecordingAuditLogger();
        ToolExecutor executor = executor(tool("audited_tool", invocation ->
                ToolResult.success("original-success")), audit);
        SecurityContext context = context("audited_tool", "task-1", "request-1");

        ToolResult result = executor.execute(context, "call-1", "audited_tool", "{}");

        assertTrue(result.success());
        assertEquals("original-success", result.content());
        List<SecurityAuditEvent> completions = audit.atStage(SecurityAuditStage.TOOL_COMPLETION);
        assertEquals(1, completions.size());
        SecurityAuditEvent completion = completions.get(0);
        assertEquals(SecurityAuditOutcome.ALLOWED, completion.outcome());
        assertEquals("task-1", completion.taskId());
        assertEquals("call-1", completion.toolCallId());
        assertEquals("request-1", completion.requestId());
        assertEquals("development-local", completion.principalId());
        assertEquals("audited_tool", completion.toolName());
    }

    @Test
    void businessFailureAndThrownToolEachWriteOneFailedCompletion() {
        RecordingAuditLogger returnedFailureAudit = new RecordingAuditLogger();
        ToolExecutor returnedFailureExecutor = executor(
                tool("failing_tool", invocation ->
                        ToolResult.failure("BUSINESS_FAILURE", "failed")),
                returnedFailureAudit);

        ToolResult returnedFailure = returnedFailureExecutor.execute(
                context("failing_tool", "task-failure", "request-failure"),
                "call-failure", "failing_tool", "{}");

        assertEquals("BUSINESS_FAILURE", returnedFailure.errorCode());
        SecurityAuditEvent returnedCompletion = returnedFailureAudit
                .atStage(SecurityAuditStage.TOOL_COMPLETION).get(0);
        assertEquals(SecurityAuditOutcome.EXECUTION_FAILED, returnedCompletion.outcome());
        assertEquals("BUSINESS_FAILURE", returnedCompletion.errorCode());

        RecordingAuditLogger thrownAudit = new RecordingAuditLogger();
        ToolExecutor thrownExecutor = executor(
                tool("throwing_tool", invocation -> {
                    throw new IllegalStateException("secret implementation detail");
                }),
                thrownAudit);

        ToolResult thrown = thrownExecutor.execute(
                context("throwing_tool", "task-throw", "request-throw"),
                "call-throw", "throwing_tool", "{}");

        assertEquals("EXECUTION_ERROR", thrown.errorCode());
        List<SecurityAuditEvent> thrownCompletions =
                thrownAudit.atStage(SecurityAuditStage.TOOL_COMPLETION);
        assertEquals(1, thrownCompletions.size());
        assertEquals(SecurityAuditOutcome.EXECUTION_FAILED, thrownCompletions.get(0).outcome());
        assertEquals("EXECUTION_ERROR", thrownCompletions.get(0).errorCode());
    }

    @Test
    void entryAuditFailurePreventsExecutionAndDoesNotWriteCompletion() {
        AtomicInteger invocations = new AtomicInteger();
        RecordingAuditLogger audit = new RecordingAuditLogger(SecurityAuditStage.TOOL_ENTRY);
        ToolExecutor executor = executor(tool("guarded_tool", invocation -> {
            invocations.incrementAndGet();
            return ToolResult.success("must-not-run");
        }), audit);

        ToolResult result = executor.execute(
                context("guarded_tool", "task-entry", "request-entry"),
                "call-entry", "guarded_tool", "{}");

        assertEquals("SECURITY_AUDIT_UNAVAILABLE", result.errorCode());
        assertEquals(0, invocations.get());
        assertEquals(1, audit.attempts(SecurityAuditStage.TOOL_ENTRY));
        assertEquals(0, audit.attempts(SecurityAuditStage.TOOL_COMPLETION));
    }

    @Test
    void completionAuditFailureHidesSuccessAndDoesNotRepeatTool() {
        AtomicInteger invocations = new AtomicInteger();
        RecordingAuditLogger audit = new RecordingAuditLogger(SecurityAuditStage.TOOL_COMPLETION);
        ToolExecutor executor = executor(tool("once_tool", invocation -> {
            invocations.incrementAndGet();
            return ToolResult.success("must-not-be-released");
        }), audit);

        ToolResult result = executor.execute(
                context("once_tool", "task-once", "request-once"),
                "call-once", "once_tool", "{}");

        assertFalse(result.success());
        assertEquals("SECURITY_AUDIT_COMPLETION_UNAVAILABLE", result.errorCode());
        assertFalse(result.content().contains("must-not-be-released"));
        assertTrue(result.content().contains("禁止自动重试"));
        assertEquals(1, invocations.get());
        assertEquals(1, audit.attempts(SecurityAuditStage.TOOL_COMPLETION));
    }

    @Test
    void completionAuditFailureOverridesBusinessFailureWithoutRepeatingTool() {
        AtomicInteger invocations = new AtomicInteger();
        RecordingAuditLogger audit = new RecordingAuditLogger(SecurityAuditStage.TOOL_COMPLETION);
        ToolExecutor executor = executor(tool("failed_once_tool", invocation -> {
            invocations.incrementAndGet();
            return ToolResult.failure("ORIGINAL_BUSINESS_ERROR", "original failure");
        }), audit);

        ToolResult result = executor.execute(
                context("failed_once_tool", "task-failed", "request-failed"),
                "call-failed", "failed_once_tool", "{}");

        assertEquals("SECURITY_AUDIT_COMPLETION_UNAVAILABLE", result.errorCode());
        assertEquals(1, invocations.get());
        assertEquals(1, audit.attempts(SecurityAuditStage.TOOL_COMPLETION));
        assertEquals(
                "ORIGINAL_BUSINESS_ERROR",
                audit.atStage(SecurityAuditStage.TOOL_COMPLETION).get(0).errorCode());
    }

    @Test
    void concurrentCallsKeepAuditCorrelationIdsIsolated() throws Exception {
        int callCount = 16;
        RecordingAuditLogger audit = new RecordingAuditLogger();
        ToolExecutor executor = executor(tool("parallel_tool", invocation ->
                ToolResult.success(invocation.toolCallId())), audit);
        Map<String, String> tasksByCall = new HashMap<>();
        Map<String, String> requestsByCall = new HashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<ToolResult>> futures = new ArrayList<>();
        try {
            for (int index = 0; index < callCount; index++) {
                String callId = "parallel-call-" + index;
                String taskId = "parallel-task-" + index;
                String requestId = "parallel-request-" + index;
                tasksByCall.put(callId, taskId);
                requestsByCall.put(callId, requestId);
                SecurityContext context = context("parallel_tool", taskId, requestId);
                futures.add(pool.submit(() ->
                        executor.execute(context, callId, "parallel_tool", "{}")));
            }
            for (Future<ToolResult> future : futures) {
                assertTrue(future.get().success());
            }
        } finally {
            pool.shutdownNow();
        }

        List<SecurityAuditEvent> completions = audit.atStage(SecurityAuditStage.TOOL_COMPLETION);
        assertEquals(callCount, completions.size());
        for (SecurityAuditEvent event : completions) {
            assertEquals(tasksByCall.get(event.toolCallId()), event.taskId());
            assertEquals(requestsByCall.get(event.toolCallId()), event.requestId());
        }
    }

    private ToolExecutor executor(AgentTool tool, SecurityAuditLogger auditLogger) {
        return SecurityTestSupport.executor(
                new ToolRegistry(List.of(tool)), objectMapper, null, auditLogger);
    }

    private SecurityContext context(String toolName, String taskId, String requestId) {
        return new SecurityContext(
                SecurityTestSupport.principal(), toolName, "default", taskId, requestId);
    }

    private AgentTool tool(String name, ToolBehavior behavior) {
        return new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(name, "completion audit test", Map.of(
                        "type", "object",
                        "properties", Map.of(),
                        "required", List.of(),
                        "additionalProperties", false));
            }

            @Override
            public ToolResult execute(ToolInvocation invocation) {
                return behavior.execute(invocation);
            }
        };
    }

    @FunctionalInterface
    private interface ToolBehavior {
        ToolResult execute(ToolInvocation invocation);
    }

    private static final class RecordingAuditLogger implements SecurityAuditLogger {
        private final List<SecurityAuditEvent> events = new CopyOnWriteArrayList<>();
        private final Map<SecurityAuditStage, AtomicInteger> attempts = new java.util.concurrent.ConcurrentHashMap<>();
        private final SecurityAuditStage failingStage;

        private RecordingAuditLogger() {
            this(null);
        }

        private RecordingAuditLogger(SecurityAuditStage failingStage) {
            this.failingStage = failingStage;
        }

        @Override
        public void record(SecurityAuditEvent event) {
            attempts.computeIfAbsent(event.stage(), ignored -> new AtomicInteger()).incrementAndGet();
            events.add(event);
            if (event.stage() == failingStage) {
                throw new IllegalStateException("injected audit failure");
            }
        }

        private int attempts(SecurityAuditStage stage) {
            AtomicInteger count = attempts.get(stage);
            return count == null ? 0 : count.get();
        }

        private List<SecurityAuditEvent> atStage(SecurityAuditStage stage) {
            return events.stream().filter(event -> event.stage() == stage).toList();
        }
    }
}
