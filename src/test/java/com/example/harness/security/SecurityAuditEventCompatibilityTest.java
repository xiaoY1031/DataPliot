package com.example.harness.security;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
        assertEquals(SecurityAuditStage.UNKNOWN, event.stage());
        assertEquals(SecurityAuditOutcome.EXECUTION_FAILED, event.outcome());
    }
}
