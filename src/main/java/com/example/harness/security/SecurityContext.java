package com.example.harness.security;

import java.util.Objects;

/** 单次工具安全调用使用的不可变可信上下文。 */
public record SecurityContext(
        Principal principal,
        String toolName,
        String dataSourceId,
        String taskId,
        String requestId) {

    public SecurityContext {
        Objects.requireNonNull(principal, "principal");
        requireText(toolName, "toolName");
        requireText(taskId, "taskId");
        requireText(requestId, "requestId");
        if (!isLogicalDataSourceId(dataSourceId)) {
            throw new IllegalArgumentException("dataSourceId 必须是逻辑标识符");
        }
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
