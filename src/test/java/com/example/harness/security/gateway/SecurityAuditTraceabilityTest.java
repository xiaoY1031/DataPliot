package com.example.harness.security.gateway;

import com.example.harness.security.AuthorizationDecision;
import com.example.harness.security.ExactToolAuthorizer;
import com.example.harness.security.OperationKind;
import com.example.harness.security.PolicyEngine;
import com.example.harness.security.PolicySnapshot;
import com.example.harness.security.Principal;
import com.example.harness.security.SecurityAuditEvent;
import com.example.harness.security.SecurityAuditLogger;
import com.example.harness.security.SecurityAuditOutcome;
import com.example.harness.security.SecurityContext;
import com.example.harness.security.SecurityErrorCode;
import com.example.harness.security.SecurityTestSupport;
import com.example.harness.security.ToolAuthorizer;
import com.example.harness.tool.ChartGenerationProperties;
import com.example.harness.tool.DatabaseToolProperties;
import com.example.harness.tool.ExecuteReadonlySqlTool;
import com.example.harness.tool.PythonAnalysisProperties;
import com.example.harness.tool.ReadonlySqlValidator;
import com.example.harness.tool.SensitiveFieldPolicy;
import com.example.harness.tool.ToolExecutor;
import com.example.harness.tool.ToolRegistry;
import com.example.harness.tool.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecurityAuditTraceabilityTest {

    private static final String TOOL_NAME = "execute_readonly_sql";
    private static final String DATA_SOURCE_ID = "default";

    @Test
    void normalSqlCanBeReconstructedFromTaskAuditRecords() {
        RecordingAuditLogger audit = new RecordingAuditLogger();
        AtomicInteger executions = new AtomicInteger();
        Fixture fixture = fixture(
                audit,
                allowPolicy(),
                new ExactToolAuthorizer(),
                plan -> {
                    executions.incrementAndGet();
                    return GatewayResult.success(new TabularResult(
                            "{\"columns\":[{\"name\":\"total\"}],\"rows\":[{\"total\":1}]}"));
                });
        SecurityContext context = context(
                SecurityTestSupport.principal(), "audit-task-normal", "audit-request-normal",
                DATA_SOURCE_ID);

        ToolResult result = fixture.executor().execute(
                context,
                "audit-call-normal",
                TOOL_NAME,
                "{\"sql\":\"SELECT COUNT(*) AS total FROM orders\"}");

        assertTrue(result.success(), result::toModelContent);
        assertEquals(1, executions.get());
        List<SecurityAuditEvent> records = audit.eventsForTask(context.taskId());
        assertEquals(4, records.size());
        assertEquals(
                List.of(
                        "TOOL_ENTRY",
                        "GATEWAY_DATABASE",
                        "GATEWAY_DATABASE_EXECUTION",
                        "TOOL_COMPLETION"),
                records.stream().map(event -> event.stage().name()).toList());
        assertEquals(
                List.of(
                        SecurityAuditOutcome.ALLOWED,
                        SecurityAuditOutcome.ALLOWED,
                        SecurityAuditOutcome.ALLOWED,
                        SecurityAuditOutcome.ALLOWED),
                records.stream().map(SecurityAuditEvent::outcome).toList());
        assertCommonCorrelation(records, context);
        assertEquals(OperationKind.TOOL_EXECUTE, records.get(0).operationKind());
        assertEquals(OperationKind.SQL_QUERY, records.get(1).operationKind());
        assertEquals(OperationKind.SQL_QUERY, records.get(2).operationKind());
        assertEquals(OperationKind.TOOL_EXECUTE, records.get(3).operationKind());
        assertEquals(records.get(1).policyVersion(), records.get(2).policyVersion());
        assertEquals(records.get(1).snapshotId(), records.get(2).snapshotId());
    }

    @Test
    void permissionDenialCanBeReconstructedAndProvesNoDatabaseExecution() {
        RecordingAuditLogger audit = new RecordingAuditLogger();
        AtomicInteger executions = new AtomicInteger();
        PolicyEngine denyingPolicy = policy(
                (context, snapshot) -> AuthorizationDecision.deny(
                        SecurityErrorCode.POLICY_DENIED));
        ToolAuthorizer allowToolEntry =
                (context, operation, snapshot) -> AuthorizationDecision.allow();
        Fixture fixture = fixture(
                audit,
                denyingPolicy,
                allowToolEntry,
                plan -> {
                    executions.incrementAndGet();
                    return GatewayResult.success(new TabularResult("{}"));
                });
        SecurityContext context = context(
                SecurityTestSupport.principal("audit-denied"),
                "audit-task-denied",
                "audit-request-denied",
                "restricted");

        ToolResult result = fixture.executor().execute(
                context,
                "audit-call-denied",
                TOOL_NAME,
                "{\"sql\":\"SELECT 1\"}");

        assertFalse(result.success());
        assertEquals(SecurityErrorCode.POLICY_DENIED.code(), result.errorCode());
        assertEquals(0, executions.get());
        List<SecurityAuditEvent> records = audit.eventsForTask(context.taskId());
        assertEquals(1, records.size());
        SecurityAuditEvent denied = records.get(0);
        assertEquals("TOOL_ENTRY", denied.stage().name());
        assertEquals(SecurityAuditOutcome.DENIED, denied.outcome());
        assertEquals(SecurityErrorCode.POLICY_DENIED.code(), denied.errorCode());
        assertEquals(context.principal().id(), denied.principalId());
        assertEquals(context.dataSourceId(), denied.dataSourceId());
        assertEquals(context.requestId(), denied.requestId());
        assertTrue(records.stream().noneMatch(event ->
                "GATEWAY_DATABASE_EXECUTION".equals(event.stage().name())));
    }

    @Test
    void databaseFailureCanBeReconstructedWithoutLeakingInternalDetails() {
        RecordingAuditLogger audit = new RecordingAuditLogger();
        AtomicInteger executions = new AtomicInteger();
        String secret = "jdbc:mysql://secret-host/orders?user=root&password=super-secret";
        Fixture fixture = fixture(
                audit,
                allowPolicy(),
                new ExactToolAuthorizer(),
                plan -> {
                    executions.incrementAndGet();
                    throw new IllegalStateException(secret);
                });
        SecurityContext context = context(
                SecurityTestSupport.principal(),
                "audit-task-failure",
                "audit-request-failure",
                DATA_SOURCE_ID);

        ToolResult result = fixture.executor().execute(
                context,
                "audit-call-failure",
                TOOL_NAME,
                "{\"sql\":\"SELECT total FROM orders\"}");

        assertFalse(result.success());
        assertEquals("SQL_EXECUTION_ERROR", result.errorCode());
        assertFalse(result.toModelContent().contains("secret-host"));
        assertFalse(result.toModelContent().contains("super-secret"));
        assertEquals(1, executions.get());
        List<SecurityAuditEvent> records = audit.eventsForTask(context.taskId());
        assertEquals(4, records.size());
        assertEquals(
                List.of(
                        "TOOL_ENTRY",
                        "GATEWAY_DATABASE",
                        "GATEWAY_DATABASE_EXECUTION",
                        "TOOL_COMPLETION"),
                records.stream().map(event -> event.stage().name()).toList());
        assertEquals(
                List.of(
                        SecurityAuditOutcome.ALLOWED,
                        SecurityAuditOutcome.ALLOWED,
                        SecurityAuditOutcome.EXECUTION_FAILED,
                        SecurityAuditOutcome.EXECUTION_FAILED),
                records.stream().map(SecurityAuditEvent::outcome).toList());
        assertEquals("SQL_EXECUTION_ERROR", records.get(2).errorCode());
        assertEquals("SQL_EXECUTION_ERROR", records.get(3).errorCode());
        assertCommonCorrelation(records, context);
        String serializedRecords = records.toString();
        assertFalse(serializedRecords.contains("secret-host"));
        assertFalse(serializedRecords.contains("super-secret"));
        assertFalse(serializedRecords.contains("jdbc:mysql"));
    }

    @Test
    void concurrentTasksRetainPrincipalRequestAndTaskCorrelation() throws Exception {
        RecordingAuditLogger audit = new RecordingAuditLogger();
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        Fixture fixture = fixture(
                audit,
                allowPolicy(),
                (context, operation, snapshot) -> AuthorizationDecision.allow(),
                plan -> {
                    entered.countDown();
                    await(release);
                    return GatewayResult.success(new TabularResult("{}"));
                });
        SecurityContext firstContext = context(
                SecurityTestSupport.principal("audit-user-a"),
                "audit-task-a",
                "audit-request-a",
                DATA_SOURCE_ID);
        SecurityContext secondContext = context(
                SecurityTestSupport.principal("audit-user-b"),
                "audit-task-b",
                "audit-request-b",
                DATA_SOURCE_ID);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            Future<ToolResult> first = pool.submit(() -> fixture.executor().execute(
                    firstContext, "audit-call-a", TOOL_NAME, "{\"sql\":\"SELECT 1\"}"));
            Future<ToolResult> second = pool.submit(() -> fixture.executor().execute(
                    secondContext, "audit-call-b", TOOL_NAME, "{\"sql\":\"SELECT 2\"}"));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            release.countDown();

            assertTrue(first.get(2, TimeUnit.SECONDS).success());
            assertTrue(second.get(2, TimeUnit.SECONDS).success());
            List<SecurityAuditEvent> firstRecords = audit.eventsForTask(firstContext.taskId());
            List<SecurityAuditEvent> secondRecords = audit.eventsForTask(secondContext.taskId());
            assertEquals(4, firstRecords.size());
            assertEquals(4, secondRecords.size());
            assertCommonCorrelation(firstRecords, firstContext);
            assertCommonCorrelation(secondRecords, secondContext);
            assertNotEquals(firstRecords.get(0).principalId(), secondRecords.get(0).principalId());
            assertNotEquals(firstRecords.get(0).requestId(), secondRecords.get(0).requestId());
            assertNotEquals(firstRecords.get(0).taskId(), secondRecords.get(0).taskId());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void postExecutionAuditFailureSuppressesAlreadyExecutedReadResultWithoutRetry() {
        AtomicInteger auditCalls = new AtomicInteger();
        SecurityAuditLogger auditLogger = event -> {
            if (auditCalls.incrementAndGet() == 3) {
                throw new IllegalStateException("audit sink unavailable");
            }
        };
        AtomicInteger executions = new AtomicInteger();
        Fixture fixture = fixture(
                auditLogger,
                allowPolicy(),
                new ExactToolAuthorizer(),
                plan -> {
                    executions.incrementAndGet();
                    return GatewayResult.success(new TabularResult("{\"rows\":[]}"));
                });
        SecurityContext context = context(
                SecurityTestSupport.principal(),
                "audit-task-post-failure",
                "audit-request-post-failure",
                DATA_SOURCE_ID);

        ToolResult result = fixture.executor().execute(
                context,
                "audit-call-post-failure",
                TOOL_NAME,
                "{\"sql\":\"SELECT 1\"}");

        assertFalse(result.success());
        assertEquals(
                SecurityErrorCode.AUDIT_COMPLETION_UNAVAILABLE.code(),
                result.errorCode());
        assertEquals(1, executions.get());
        assertEquals(4, auditCalls.get());
    }

    private Fixture fixture(
            SecurityAuditLogger auditLogger,
            PolicyEngine policyEngine,
            ToolAuthorizer toolAuthorizer,
            QueryExecutor queryExecutor) {
        DefaultSecurityGateway gateway = new DefaultSecurityGateway(
                policyEngine,
                toolAuthorizer,
                dataSourceId -> DATA_SOURCE_ID.equals(dataSourceId),
                new ReadonlySqlValidator(new SensitiveFieldPolicy(new DatabaseToolProperties())),
                queryExecutor,
                plan -> GatewayResult.failure("NOT_USED", "not used"),
                unusedMetadataExecutor(),
                auditLogger,
                new PythonAnalysisProperties(),
                new ChartGenerationProperties());
        ToolExecutor executor = new ToolExecutor(
                new ToolRegistry(List.of(new ExecuteReadonlySqlTool(gateway))),
                new ObjectMapper(),
                null,
                policyEngine,
                toolAuthorizer,
                auditLogger);
        return new Fixture(executor);
    }

    private PolicyEngine allowPolicy() {
        return policy((context, snapshot) -> AuthorizationDecision.allow());
    }

    private PolicyEngine policy(DataSourceDecision decision) {
        PolicySnapshot snapshot = SecurityTestSupport.snapshot(
                "audit-v1",
                TOOL_NAME,
                Set.of(OperationKind.TOOL_EXECUTE, OperationKind.SQL_QUERY));
        return new PolicyEngine() {
            @Override
            public PolicySnapshot acquireSnapshot() {
                return snapshot;
            }

            @Override
            public AuthorizationDecision authorizeDataSource(
                    SecurityContext context,
                    PolicySnapshot currentSnapshot) {
                return decision.authorize(context, currentSnapshot);
            }
        };
    }

    private MetadataExecutor unusedMetadataExecutor() {
        return new MetadataExecutor() {
            @Override
            public GatewayResult<MetadataResult> execute(ApprovedMetadataPlan plan) {
                return GatewayResult.failure("NOT_USED", "not used");
            }

            @Override
            public GatewayResult<SampleQueryPreparation> prepareSample(ApprovedSamplePlan plan) {
                return GatewayResult.failure("NOT_USED", "not used");
            }
        };
    }

    private SecurityContext context(
            Principal principal,
            String taskId,
            String requestId,
            String dataSourceId) {
        return new SecurityContext(
                principal,
                TOOL_NAME,
                dataSourceId,
                taskId,
                requestId);
    }

    private static void assertCommonCorrelation(
            List<SecurityAuditEvent> records,
            SecurityContext context) {
        assertTrue(records.stream().allMatch(event ->
                context.taskId().equals(event.taskId())));
        assertTrue(records.stream().allMatch(event ->
                context.requestId().equals(event.requestId())));
        assertTrue(records.stream().allMatch(event ->
                context.principal().id().equals(event.principalId())));
        assertTrue(records.stream().allMatch(event ->
                context.toolName().equals(event.toolName())));
        assertTrue(records.stream().allMatch(event ->
                context.dataSourceId().equals(event.dataSourceId())));
        assertTrue(records.stream().allMatch(event ->
                "audit-v1".equals(event.policyVersion())));
        assertEquals(1, records.stream()
                .map(SecurityAuditEvent::snapshotId)
                .distinct()
                .count());
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(2, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待并发审计同步点超时");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @FunctionalInterface
    private interface DataSourceDecision {
        AuthorizationDecision authorize(SecurityContext context, PolicySnapshot snapshot);
    }

    private record Fixture(ToolExecutor executor) {
    }

    private static final class RecordingAuditLogger implements SecurityAuditLogger {
        private final List<SecurityAuditEvent> events = new CopyOnWriteArrayList<>();

        @Override
        public void record(SecurityAuditEvent event) {
            events.add(event);
        }

        private List<SecurityAuditEvent> eventsForTask(String taskId) {
            return events.stream()
                    .filter(event -> taskId.equals(event.taskId()))
                    .toList();
        }
    }
}
