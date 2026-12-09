package com.example.harness.controller;

import com.example.harness.security.Principal;
import com.example.harness.security.SecurityAccessException;
import com.example.harness.security.SecurityErrorCode;
import com.example.harness.task.TaskState;
import com.example.harness.task.TaskStore;
import com.example.harness.trace.ToolTraceRecorder;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static com.example.harness.security.SecurityTestSupport.principal;

class TaskControllerTest {

    @Test
    void returnsTraceWhenPresent() {
        ObjectMapper objectMapper = new ObjectMapper();
        ToolTraceRecorder recorder = new ToolTraceRecorder(objectMapper);
        Principal principal = principal();
        TaskStore store = new TaskStore();
        TaskState task = store.create(principal, "trace test");
        MDC.put("taskId", task.taskId());
        MDC.put("turnId", "u1");
        try {
            recorder.record("search_schema", "c1", "{\"keywords\":[\"金额\"]}", true, null, "{\"match_count\":1}", 5);
        } finally {
            MDC.clear();
        }
        TaskController controller = new TaskController(recorder, store, () -> principal);
        ResponseEntity<?> response = controller.trace(task.taskId());
        assertEquals(HttpStatus.OK, response.getStatusCode());
    }

    @Test
    void returns404WhenAbsent() {
        Principal principal = principal();
        TaskController controller = new TaskController(
                new ToolTraceRecorder(new ObjectMapper()),
                new TaskStore(),
                () -> principal);
        ResponseEntity<?> response = controller.trace("missing");
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    }

    @Test
    void rejectsTraceRequestWhenPrincipalResolutionFails() {
        TaskController controller = new TaskController(
                new ToolTraceRecorder(new ObjectMapper()),
                new TaskStore(),
                () -> {
                    throw new SecurityAccessException(SecurityErrorCode.PRINCIPAL_UNKNOWN);
                });

        ResponseEntity<?> response = controller.trace("task-from-another-request");

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals(
                Map.of("error", "SECURITY_PRINCIPAL_UNKNOWN"),
                response.getBody());
    }

    @Test
    void rejectsAnotherPrincipalReadingAnExistingTaskTrace() {
        ObjectMapper objectMapper = new ObjectMapper();
        ToolTraceRecorder recorder = new ToolTraceRecorder(objectMapper);
        Principal owner = principal("owner-a");
        Principal other = principal("owner-b");
        TaskStore store = new TaskStore();
        TaskState task = store.create(owner, "private trace");
        MDC.put("taskId", task.taskId());
        try {
            recorder.record("list_tables", "call-a", "{}", true, null, "{}", 1);
        } finally {
            MDC.clear();
        }
        TaskController controller = new TaskController(recorder, store, () -> other);

        ResponseEntity<?> response = controller.trace(task.taskId());

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals(Map.of("error", "SECURITY_TASK_ACCESS_DENIED"), response.getBody());
    }
}
