package com.example.harness.security;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class SecurityAuditEventCompatibilityTest {

    @Test
    void legacyConstructorWithoutOutcomeUsesUnknownStageAndUnavailableTask() {
        SecurityAuditEvent event = new SecurityAuditEvent(
                "principal",
                "execute_readonly_sql",
                "default",
                "request-1",
                OperationKind.SQL_QUERY,
                "v1",
                "sha256:" + "0".repeat(64),
                true,
                Instant.now(),
                null);

        assertEquals("unavailable", event.taskId());
        assertNull(event.toolCallId());
        assertEquals(SecurityAuditStage.UNKNOWN, event.stage());
        assertEquals(SecurityAuditOutcome.ALLOWED, event.outcome());
    }

    @Test
    void legacyConstructorWithOutcomeUsesUnknownStageAndUnavailableTask() {
        SecurityAuditEvent event = new SecurityAuditEvent(
                "principal",
                "execute_readonly_sql",
                "default",
                "request-2",
                OperationKind.SQL_QUERY,
                "v1",
                "sha256:" + "0".repeat(64),
                false,
                Instant.now(),
                "QUERY_TIMEOUT",
                SecurityAuditOutcome.EXECUTION_FAILED);

        assertEquals("unavailable", event.taskId());
        assertNull(event.toolCallId());
        assertEquals(SecurityAuditStage.UNKNOWN, event.stage());
        assertEquals(SecurityAuditOutcome.EXECUTION_FAILED, event.outcome());
    }

    @Test
    void canonicalConstructorCarriesExplicitToolCallId() {
        SecurityAuditEvent event = new SecurityAuditEvent(
                "principal",
                "execute_readonly_sql",
                "default",
                "task-1",
                "call-1",
                "request-1",
                SecurityAuditStage.TOOL_ENTRY,
                OperationKind.TOOL_EXECUTE,
                "v1",
                "sha256:" + "0".repeat(64),
                true,
                Instant.now(),
                null,
                SecurityAuditOutcome.ALLOWED);

        assertEquals("call-1", event.toolCallId());
    }
}
