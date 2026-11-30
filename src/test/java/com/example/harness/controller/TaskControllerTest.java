package com.example.harness.controller;

import com.example.harness.trace.ToolTraceRecorder;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TaskControllerTest {

    @Test
    void returnsTraceWhenPresent() {
        ObjectMapper objectMapper = new ObjectMapper();
        ToolTraceRecorder recorder = new ToolTraceRecorder(objectMapper);
        MDC.put("taskId", "t1");
        MDC.put("turnId", "u1");
        try {
            recorder.record("search_schema", "c1", "{\"keywords\":[\"金额\"]}", true, null, "{\"match_count\":1}", 5);
        } finally {
            MDC.clear();
        }
        TaskController controller = new TaskController(recorder);
        ResponseEntity<?> response = controller.trace("t1");
        assertEquals(HttpStatus.OK, response.getStatusCode());
    }

    @Test
    void returns404WhenAbsent() {
        TaskController controller = new TaskController(new ToolTraceRecorder(new ObjectMapper()));
        ResponseEntity<?> response = controller.trace("missing");
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    }
}
