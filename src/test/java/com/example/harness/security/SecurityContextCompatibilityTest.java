package com.example.harness.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;

class SecurityContextCompatibilityTest {

    @Test
    void fiveArgumentConstructorRemainsCompatible() {
        SecurityContext context = new SecurityContext(
                SecurityTestSupport.principal(),
                "list_tables",
                "default",
                "task-1",
                "request-1");

        assertNull(context.toolCallId());
        assertEquals("task-1", context.taskId());
        assertEquals("request-1", context.requestId());
    }

    @Test
    void explicitToolCallIdAndImmutableCopyPreserveOtherFields() {
        SecurityContext original = new SecurityContext(
                SecurityTestSupport.principal(),
                "list_tables",
                "default",
                "task-1",
                null,
                "request-1");

        SecurityContext correlated = original.withToolCallId("call-1");

        assertNotSame(original, correlated);
        assertNull(original.toolCallId());
        assertEquals("call-1", correlated.toolCallId());
        assertEquals(original.principal(), correlated.principal());
        assertEquals(original.toolName(), correlated.toolName());
        assertEquals(original.dataSourceId(), correlated.dataSourceId());
        assertEquals(original.taskId(), correlated.taskId());
        assertEquals(original.requestId(), correlated.requestId());
        assertNull(correlated.withToolCallId(null).toolCallId());
    }
}
