package com.example.harness.tool;

import com.example.harness.security.SecurityAuditEvent;
import com.example.harness.trace.ToolTraceRecorder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.HashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.example.harness.security.SecurityTestSupport.execute;
import static com.example.harness.security.SecurityTestSupport.executor;

class ToolExecutorTraceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private AgentTool fakeTool() {
        return new AgentTool() {
            @Override
            public ToolDefinition definition() {
                Map<String, Object> params = new HashMap<>();
                params.put("type", "object");
                params.put("properties", Map.of());
                params.put("required", List.of());
                return new ToolDefinition("fake_tool", "测试用工具", params);
            }

            @Override
            public ToolResult execute(ToolInvocation invocation) {
                return ToolResult.success("{\"ok\":true}");
            }
        };
    }

    @Test
    void recordsToolCallsThroughUnifiedExecutorPath() {
        ToolTraceRecorder recorder = new ToolTraceRecorder(objectMapper);
        ToolRegistry registry = new ToolRegistry(List.of(fakeTool()));
        ToolExecutor executor = executor(registry, objectMapper, recorder);

        MDC.put("taskId", "t1");
        MDC.put("turnId", "u1");
        MDC.put("llmCallNo", "3");
        try {
            ToolResult result = execute(executor, "call_x", "fake_tool", "{\"a\":1}");
            assertTrue(result.success());
        } finally {
            MDC.clear();
        }

        JsonNode trace = recorder.traceFor("t1");
        assertNotNull(trace);
        assertEquals(1, trace.path("recordCount").asInt());
        JsonNode record = trace.path("records").get(0);
        assertEquals("fake_tool", record.path("toolName").asText());
        assertEquals("success", record.path("status").asText());
        assertEquals(3, record.path("llmCallNo").asInt());
        assertEquals("call_x", record.path("toolCallId").asText());
    }

    @Test
    void recordsFailureAndUnknownToolThroughSamePath() {
        ToolTraceRecorder recorder = new ToolTraceRecorder(objectMapper);
        ToolRegistry registry = new ToolRegistry(List.of(fakeTool()));
        ToolExecutor executor = executor(registry, objectMapper, recorder);

        MDC.put("taskId", "t2");
        MDC.put("turnId", "u2");
        MDC.put("llmCallNo", "1");
        try {
            ToolResult unknown = execute(executor, "call_y", "missing_tool", "{}");
            assertFalse(unknown.success());
            ToolResult malformed = execute(executor, "call_z", "fake_tool", "not-json");
            assertFalse(malformed.success());
        } finally {
            MDC.clear();
        }

        JsonNode trace = recorder.traceFor("t2");
        assertEquals(2, trace.path("recordCount").asInt());
        assertEquals("SECURITY_TOOL_UNKNOWN", trace.path("records").get(0).path("errorCode").asText());
        assertEquals("INVALID_ARGUMENTS", trace.path("records").get(1).path("errorCode").asText());
    }

    @Test
    void hidesToolRuntimeExceptionDetailsFromModelAndTrace() {
        AgentTool throwingTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return emptyDefinition("throwing_tool");
            }

            @Override
            public ToolResult execute(ToolInvocation invocation) {
                throw new IllegalStateException(
                        "jdbc:mysql://private-host/db password=super-secret");
            }
        };
        ToolTraceRecorder recorder = new ToolTraceRecorder(objectMapper);
        ToolExecutor executor = executor(
                new ToolRegistry(List.of(throwingTool)), objectMapper, recorder);

        MDC.put("taskId", "t-runtime");
        try {
            ToolResult result = execute(
                    executor, "call_runtime", "throwing_tool", "{}");

            assertFalse(result.success());
            assertEquals("EXECUTION_ERROR", result.errorCode());
            assertEquals("工具执行失败", result.content());
            assertFalse(result.toModelContent().contains("private-host"));
            assertFalse(result.toModelContent().contains("super-secret"));
        } finally {
            MDC.clear();
        }

        String trace = recorder.traceFor("t-runtime").toString();
        assertFalse(trace.contains("private-host"));
        assertFalse(trace.contains("super-secret"));
    }

    @Test
    void convertsNullAndSchemaFailuresToStableResultsWithoutInvokingInvalidCalls() {
        AtomicInteger invocations = new AtomicInteger();
        AgentTool typedTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                Map<String, Object> params = new HashMap<>();
                params.put("type", "object");
                params.put("properties", Map.of(
                        "count", Map.of("type", "integer")));
                params.put("required", List.of("count"));
                params.put("additionalProperties", false);
                return new ToolDefinition("typed_tool", "测试参数校验", params);
            }

            @Override
            public ToolResult execute(ToolInvocation invocation) {
                invocations.incrementAndGet();
                return null;
            }
        };
        ToolExecutor executor = executor(
                new ToolRegistry(List.of(typedTool)), objectMapper, null);

        ToolResult missing = execute(executor, "call_missing", "typed_tool", "{}");
        ToolResult wrongType = execute(
                executor, "call_type", "typed_tool", "{\"count\":\"1\"}");
        ToolResult nullResult = execute(
                executor, "call_null", "typed_tool", "{\"count\":1}");

        assertEquals("INVALID_ARGUMENTS", missing.errorCode());
        assertEquals("INVALID_ARGUMENTS", wrongType.errorCode());
        assertEquals("EXECUTION_ERROR", nullResult.errorCode());
        assertEquals("工具没有返回执行结果", nullResult.content());
        assertEquals(1, invocations.get());
    }

    @Test
    void mandatoryAuditFailurePreventsToolInvocation() {
        AtomicInteger invocations = new AtomicInteger();
        AgentTool countedTool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return emptyDefinition("counted_tool");
            }

            @Override
            public ToolResult execute(ToolInvocation invocation) {
                invocations.incrementAndGet();
                return ToolResult.success("ok");
            }
        };
        ToolExecutor executor = com.example.harness.security.SecurityTestSupport.executor(
                new ToolRegistry(List.of(countedTool)),
                objectMapper,
                null,
                event -> {
                    throw new IllegalStateException("audit password=secret");
                });

        ToolResult result = execute(executor, "call_audit", "counted_tool", "{}");

        assertEquals("SECURITY_AUDIT_UNAVAILABLE", result.errorCode());
        assertEquals(0, invocations.get());
    }

    @Test
    void bindsToolCallIdIntoEntryAndDeniedAuditsWithoutUsingMdc() {
        List<SecurityAuditEvent> events = new ArrayList<>();
        ToolRegistry registry = new ToolRegistry(List.of(fakeTool()));
        ToolExecutor executor = com.example.harness.security.SecurityTestSupport.executor(
                registry, objectMapper, null, events::add);

        ToolResult result = execute(executor, "call-correlation", "fake_tool", "{}");
        ToolResult denied = executor.execute("call-no-context", "fake_tool", "{}");

        assertTrue(result.success());
        assertFalse(denied.success());
        assertEquals(3, events.size());
        assertEquals("call-correlation", events.get(0).toolCallId());
        assertEquals("call-correlation", events.get(1).toolCallId());
        assertEquals("call-no-context", events.get(2).toolCallId());
    }

    private ToolDefinition emptyDefinition(String name) {
        Map<String, Object> params = new HashMap<>();
        params.put("type", "object");
        params.put("properties", Map.of());
        params.put("required", List.of());
        params.put("additionalProperties", false);
        return new ToolDefinition(name, "测试用工具", params);
    }
}
