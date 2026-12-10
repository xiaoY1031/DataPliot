package com.example.harness.security;

import java.util.Objects;

/** 单次工具安全调用使用的不可变可信上下文。 */
public record SecurityContext(
        Principal principal,
        String toolName,
        String dataSourceId,
        String taskId,
        String toolCallId,
        String requestId) {

    /** 保留 Batch 2B-4A 之前的五参数构造方式。 */
    public SecurityContext(
            Principal principal,
            String toolName,
            String dataSourceId,
            String taskId,
            String requestId) {
        this(principal, toolName, dataSourceId, taskId, null, requestId);
    }

    public SecurityContext {
        Objects.requireNonNull(principal, "principal");
        requireText(toolName, "toolName");
        requireText(taskId, "taskId");
        requireText(requestId, "requestId");
        if (!isLogicalDataSourceId(dataSourceId)) {
            throw new IllegalArgumentException("dataSourceId 必须是逻辑标识符");
        }
    }

    /** 返回仅替换工具调用关联标识的新上下文。 */
    public SecurityContext withToolCallId(String value) {
        return new SecurityContext(
                principal, toolName, dataSourceId, taskId, value, requestId);
    }

    public static boolean isLogicalDataSourceId(String value) {
        return value != null
                && value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
                && !value.regionMatches(true, 0, "jdbc", 0, 4);
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
    }
}
