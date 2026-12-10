package com.example.harness.mcp;

import org.slf4j.MDC;

import java.util.UUID;

/** 为一次无状态 MCP Tool 调用建立服务端标识和 Trace 关联上下文。 */
final class McpInvocationContext implements AutoCloseable {

    private static final String TASK_ID_KEY = "taskId";

    private final String taskId;
    private final String toolCallId;
    private final String previousTaskId;
    private boolean closed;

    private McpInvocationContext(String taskId, String toolCallId, String previousTaskId) {
        this.taskId = taskId;
        this.toolCallId = toolCallId;
        this.previousTaskId = previousTaskId;
    }

    static McpInvocationContext open() {
        String previousTaskId = MDC.get(TASK_ID_KEY);
        String taskId = UUID.randomUUID().toString();
        String toolCallId = UUID.randomUUID().toString();
        MDC.put(TASK_ID_KEY, taskId);
        return new McpInvocationContext(taskId, toolCallId, previousTaskId);
    }

    String taskId() {
        return taskId;
    }

    String toolCallId() {
        return toolCallId;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (previousTaskId == null) {
            MDC.remove(TASK_ID_KEY);
        } else {
            MDC.put(TASK_ID_KEY, previousTaskId);
        }
    }
}
