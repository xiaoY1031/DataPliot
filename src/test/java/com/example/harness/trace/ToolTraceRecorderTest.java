package com.example.harness.trace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolTraceRecorderTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private ToolTraceRecorder recorder;

    @BeforeEach
    void setUp() {
        recorder = new ToolTraceRecorder(objectMapper);
        MDC.put("taskId", "task-1");
        MDC.put("turnId", "turn-1");
        MDC.put("llmCallNo", "2");
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    void recordsSuccessCallWithContextAndSequence() {
        recorder.record("search_schema", "call_1", "{\"keywords\":[\"金额\"]}", true, null, "{\"match_count\":1}", 10);
        recorder.record("search_schema", "call_2", "{\"keywords\":[\"支付\"]}", true, null, "{\"match_count\":2}", 11);

        JsonNode trace = recorder.traceFor("task-1");
        assertNotNull(trace);
        assertEquals(2, trace.path("recordCount").asInt());

        JsonNode first = trace.path("records").get(0);
        assertEquals(1, first.path("seq").asInt());
        assertEquals("search_schema", first.path("toolName").asText());
        assertEquals("success", first.path("status").asText());
        assertEquals("task-1", first.path("taskId").asText());
        assertEquals("turn-1", first.path("turnId").asText());
        assertEquals(2, first.path("llmCallNo").asInt());
        assertEquals("call_1", first.path("toolCallId").asText());
        assertTrue(first.path("arguments").path("keywords").isArray());
        assertEquals(2, trace.path("records").get(1).path("seq").asInt());
    }

    @Test
    void recordsFailureWithErrorCode() {
        recorder.record("execute_readonly_sql", "call_3", "{\"sql\":\"select 1\"}", false, "SQL_SYNTAX_ERROR", "bad sql", 5);

        JsonNode record = recorder.traceFor("task-1").path("records").get(0);
        assertEquals("failure", record.path("status").asText());
        assertEquals("SQL_SYNTAX_ERROR", record.path("errorCode").asText());
        assertEquals("SQL_SYNTAX_ERROR", record.path("result").path("errorCode").asText());
    }

    @Test
    void sanitizesSensitiveContent() {
        recorder.record("read_file", "call_4", "{\"path\":\".env\"}", true, null, "api_key=abc123 email=a@b.com", 5);

        JsonNode record = recorder.traceFor("task-1").path("records").get(0);
        String resultText = record.path("result").toString();
        assertFalse(resultText.contains("abc123"));
        assertFalse(resultText.contains("a@b.com"));
    }

    @Test
    void truncatesOversizedResultAndMarksMetadata() throws Exception {
        StringBuilder sb = new StringBuilder("{\"rows\":[");
        for (int i = 0; i < 5000; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"id\":").append(i).append(",\"name\":\"店铺-").append(i).append("\"}");
        }
        sb.append("],\"rowCount\":5000}");
        String huge = sb.toString();

        recorder.record("execute_readonly_sql", "call_5", "{\"sql\":\"select * from big\"}", true, null, huge, 5);

        JsonNode record = recorder.traceFor("task-1").path("records").get(0);
        assertTrue(record.path("resultTruncated").asBoolean());
        assertTrue(record.path("resultOriginalSizeBytes").asInt() > ToolTraceRecorder.MAX_RESULT_BYTES);
        // 截断后仍是合法 JSON
        assertNotNull(objectMapper.readTree(record.path("result").toString()));
    }

    @Test
    void missingTaskIdIsSkippedSilently() {
        MDC.remove("taskId");
        assertDoesNotThrow(() -> recorder.record("t", "c", "{}", true, null, "{}", 0));
        assertNull(recorder.traceFor("task-1"));
    }

    @Test
    void recordNeverThrowsOnEdgeInputs() {
        assertDoesNotThrow(() -> recorder.record(null, null, null, false, null, null, -1));
        assertDoesNotThrow(() -> recorder.record("x".repeat(1000), "c", "not-json", true, null, "plain text", 0));
    }
}
