package com.example.harness.controller;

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

    public TaskController(ToolTraceRecorder traceRecorder) {
        this.traceRecorder = traceRecorder;
    }

    @GetMapping("/api/trace/{taskId}")
    public ResponseEntity<?> trace(@PathVariable String taskId) {
        JsonNode trace = traceRecorder.traceFor(taskId);
        if (trace == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "trace_not_found", "taskId", taskId));
        }
        return ResponseEntity.ok(trace);
    }
}
