package com.example.harness.tool;

import com.example.harness.trace.ToolTraceRecorder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
}
