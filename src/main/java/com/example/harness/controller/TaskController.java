package com.example.harness.controller;

import com.example.harness.security.Principal;
import com.example.harness.security.PrincipalResolver;
import com.example.harness.security.SecurityAccessException;
import com.example.harness.task.TaskStore;
import com.example.harness.trace.ToolTraceRecorder;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 提供只读的工具调用轨迹查询，供评测 Runner 按 taskId 拉取。 */
@RestController
public class TaskController {

    private final ToolTraceRecorder traceRecorder;
    private final TaskStore taskStore;
    private final PrincipalResolver principalResolver;

    public TaskController(
            ToolTraceRecorder traceRecorder,
            TaskStore taskStore,
            PrincipalResolver principalResolver) {
        this.traceRecorder = traceRecorder;
        this.taskStore = taskStore;
        this.principalResolver = principalResolver;
    }

    @GetMapping("/api/trace/{taskId}")
    public ResponseEntity<?> trace(@PathVariable String taskId) {
        final Principal principal;
        try {
            principal = principalResolver.resolvePrincipal();
        } catch (SecurityAccessException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("error", e.error().code()));
        }
        try {
            taskStore.require(taskId, principal);
        } catch (TaskStore.UnknownTaskException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "trace_not_found"));
        } catch (TaskStore.TaskAccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("error", e.errorCode()));
        }
        JsonNode trace = traceRecorder.traceFor(taskId);
        if (trace == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "trace_not_found"));
        }
        return ResponseEntity.ok(trace);
    }
}
