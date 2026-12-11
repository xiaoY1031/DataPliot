package com.example.harness.security.gateway;

import com.example.harness.security.AuthorizationDecision;
import com.example.harness.security.ExactToolAuthorizer;
import com.example.harness.security.OperationKind;
import com.example.harness.security.PolicyAccess;
import com.example.harness.security.PolicyEngine;
import com.example.harness.security.PolicySnapshot;
import com.example.harness.security.SecurityAuditEvent;
import com.example.harness.security.SecurityAuditLogger;
import com.example.harness.security.SecurityAuditStage;
import com.example.harness.security.SecurityContext;
import com.example.harness.security.SecurityErrorCode;
import com.example.harness.security.SecurityTestSupport;
import com.example.harness.security.YamlPolicyEngine;
import com.example.harness.task.TaskState;
import com.example.harness.task.TaskStore;
import com.example.harness.tool.ChartGenerationProperties;
import com.example.harness.tool.ExecuteReadonlySqlTool;
import com.example.harness.tool.PythonAnalysisProperties;
import com.example.harness.tool.ReadonlySqlValidator;
import com.example.harness.tool.SensitiveFieldPolicy;
import com.example.harness.tool.ToolExecutor;
import com.example.harness.tool.ToolRegistry;
import com.example.harness.tool.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class TaskPolicyTimelineSecurityTest {

    private static final String TOOL_NAME = "execute_readonly_sql";
    private static final String DATA_SOURCE_ID = "default";

    @TempDir
    Path tempDir;

    @Test
    void sameTaskUsesUpdatedPolicyAndCorrelatesBothAuthorizationStages() throws IOException {
        Path policyFile = tempDir.resolve("same-task-policy.yml");
        writePolicy(policyFile, "v1", "ALLOW", false);
        List<SecurityAuditEvent> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<ApprovedQueryPlan> plans = new java.util.concurrent.CopyOnWriteArrayList<>();
        FullChainFixture fixture = fullChainFixture(policyFile, events, plans);

        ToolResult first = fixture.execute(context("task-shared", "request-v1"), "call-v1");
        writePolicy(policyFile, "v2", "ALLOW", true);
        ToolResult second = fixture.execute(context("task-shared", "request-v2"), "call-v2");

        assertTrue(first.success(), first::toModelContent);
        assertTrue(second.success(), second::toModelContent);
        assertEquals(List.of("v1", "v2"),
                plans.stream().map(plan -> plan.policyVersion().value()).toList());
        assertNotEquals(plans.get(0).snapshotId(), plans.get(1).snapshotId());
        assertEquals(List.of(
                        SecurityAuditStage.TOOL_ENTRY,
                        SecurityAuditStage.GATEWAY_DATABASE,
                        SecurityAuditStage.GATEWAY_DATABASE_EXECUTION,
                        SecurityAuditStage.TOOL_COMPLETION,
                        SecurityAuditStage.TOOL_ENTRY,
                        SecurityAuditStage.GATEWAY_DATABASE,
                        SecurityAuditStage.GATEWAY_DATABASE_EXECUTION,
                        SecurityAuditStage.TOOL_COMPLETION),
                events.stream().map(SecurityAuditEvent::stage).toList());
        assertTrue(events.stream().allMatch(event -> "task-shared".equals(event.taskId())));
        assertEquals(List.of(
                        "request-v1", "request-v1", "request-v1", "request-v1",
                        "request-v2", "request-v2", "request-v2", "request-v2"),
                events.stream().map(SecurityAuditEvent::requestId).toList());
        assertEquals(List.of("v1", "v1", "v1", "v1", "v2", "v2", "v2", "v2"),
                events.stream().map(SecurityAuditEvent::policyVersion).toList());
        assertEquals(plans.get(0).snapshotId().value(), events.get(1).snapshotId());
        assertEquals(plans.get(1).snapshotId().value(), events.get(5).snapshotId());
    }

    @Test
    void policyTighteningDeniesLaterOperationWithoutInheritingTaskHistory() throws IOException {
        Path policyFile = tempDir.resolve("tightening-policy.yml");
        writePolicy(policyFile, "v1", "ALLOW", false);
        List<SecurityAuditEvent> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<ApprovedQueryPlan> plans = new java.util.concurrent.CopyOnWriteArrayList<>();
        DefaultSecurityGateway gateway = gateway(
                yamlEngine(policyFile, events::add),
                plan -> {
                    plans.add(plan);
                    return GatewayResult.success(new TabularResult("{}"));
                },
                events::add);

        GatewayResult<TabularResult> allowed = gateway.executeSql(
                context("task-tightening", "request-v1"), new SqlQueryRequest("SELECT 1"));
        writePolicy(policyFile, "v2", "DENY", true);
        GatewayResult<TabularResult> denied = gateway.executeSql(
                context("task-tightening", "request-v2"), new SqlQueryRequest("SELECT 1"));

        assertTrue(allowed.success());
        assertFalse(denied.success());
        assertEquals(SecurityErrorCode.POLICY_DENIED.code(), denied.errorCode());
        assertEquals(1, plans.size());
        assertEquals("v1", plans.get(0).policyVersion().value());
        assertEquals(List.of("task-tightening", "task-tightening", "task-tightening"),
                events.stream().map(SecurityAuditEvent::taskId).toList());
        assertEquals(List.of("v1", "v1", "v2"),
                events.stream().map(SecurityAuditEvent::policyVersion).toList());
        assertNotEquals(events.get(0).snapshotId(), events.get(2).snapshotId());
        assertEquals(SecurityAuditStage.GATEWAY_DATABASE, events.get(2).stage());
        assertFalse(events.get(2).authorized());
    }

    @Test
    void policyRelaxationReauthorizesLaterOperationAndBindsNewPlanIdentity() throws IOException {
        Path policyFile = tempDir.resolve("relaxing-policy.yml");
        writePolicy(policyFile, "v1", "DENY", false);
        List<SecurityAuditEvent> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<ApprovedQueryPlan> plans = new java.util.concurrent.CopyOnWriteArrayList<>();
        DefaultSecurityGateway gateway = gateway(
                yamlEngine(policyFile, events::add),
                plan -> {
                    plans.add(plan);
                    return GatewayResult.success(new TabularResult("{}"));
                },
                events::add);

        GatewayResult<TabularResult> denied = gateway.executeSql(
                context("task-relaxing", "request-v1"), new SqlQueryRequest("SELECT 1"));
        writePolicy(policyFile, "v2", "ALLOW", true);
        GatewayResult<TabularResult> allowed = gateway.executeSql(
                context("task-relaxing", "request-v2"), new SqlQueryRequest("SELECT 1"));

        assertFalse(denied.success());
        assertEquals(SecurityErrorCode.POLICY_DENIED.code(), denied.errorCode());
        assertTrue(allowed.success());
        assertEquals(1, plans.size());
        assertEquals("v2", plans.get(0).policyVersion().value());
        assertEquals(plans.get(0).snapshotId().value(), events.get(1).snapshotId());
        assertEquals(List.of("v1", "v2", "v2"),
                events.stream().map(SecurityAuditEvent::policyVersion).toList());
        assertTrue(events.stream().allMatch(event -> "task-relaxing".equals(event.taskId())));
    }

    @Test
    void differentTasksCanExecuteAcrossPolicyUpdateWithCompleteSnapshots() throws Exception {
        PolicySnapshot v1 = snapshot("v1", false);
        PolicySnapshot v2 = snapshot("v2", true);
        SwitchablePolicyEngine policy = new SwitchablePolicyEngine(v1);
        CountDownLatch firstEnteredExecutor = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger activeExecutions = new AtomicInteger();
        AtomicInteger maxActiveExecutions = new AtomicInteger();
        ConcurrentLinkedQueue<ApprovedQueryPlan> plans = new ConcurrentLinkedQueue<>();
        DefaultSecurityGateway gateway = gateway(
                policy,
                plan -> {
                    plans.add(plan);
                    int active = activeExecutions.incrementAndGet();
                    maxActiveExecutions.accumulateAndGet(active, Math::max);
                    try {
                        if (plan.policyVersion().value().equals("v1")) {
                            firstEnteredExecutor.countDown();
                            await(releaseFirst);
                        }
                        return GatewayResult.success(new TabularResult("{}"));
                    } finally {
                        activeExecutions.decrementAndGet();
                    }
                },
                event -> { });
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            Future<GatewayResult<TabularResult>> first = pool.submit(() -> gateway.executeSql(
                    context("task-a", "request-a"), new SqlQueryRequest("SELECT 1")));
            assertTrue(firstEnteredExecutor.await(2, TimeUnit.SECONDS));
            policy.publish(v2);
            Future<GatewayResult<TabularResult>> second = pool.submit(() -> gateway.executeSql(
                    context("task-b", "request-b"), new SqlQueryRequest("SELECT 1")));

            assertTrue(second.get(2, TimeUnit.SECONDS).success());
            releaseFirst.countDown();
            assertTrue(first.get(2, TimeUnit.SECONDS).success());

            assertEquals(2, maxActiveExecutions.get());
            assertEquals(Set.of(v1.snapshotId(), v2.snapshotId()),
                    plans.stream().map(ApprovedQueryPlan::snapshotId)
                            .collect(java.util.stream.Collectors.toSet()));
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void sameTaskLockSerializesGatewayOperationsAcrossPolicyUpdate() throws Exception {
        PolicySnapshot v1 = snapshot("v1", false);
        PolicySnapshot v2 = snapshot("v2", true);
        SwitchablePolicyEngine policy = new SwitchablePolicyEngine(v1);
        CountDownLatch firstEnteredExecutor = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondSubmitted = new CountDownLatch(1);
        AtomicInteger activeExecutions = new AtomicInteger();
        AtomicInteger maxActiveExecutions = new AtomicInteger();
        ConcurrentLinkedQueue<ApprovedQueryPlan> plans = new ConcurrentLinkedQueue<>();
        DefaultSecurityGateway gateway = gateway(
                policy,
                plan -> {
                    plans.add(plan);
                    int active = activeExecutions.incrementAndGet();
                    maxActiveExecutions.accumulateAndGet(active, Math::max);
                    try {
                        if (plan.policyVersion().value().equals("v1")) {
                            firstEnteredExecutor.countDown();
                            await(releaseFirst);
                        }
                        return GatewayResult.success(new TabularResult("{}"));
                    } finally {
                        activeExecutions.decrementAndGet();
                    }
                },
                event -> { });
        TaskStore taskStore = new TaskStore();
        TaskState task = taskStore.create(SecurityTestSupport.principal(), "策略更新串行测试");
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            Future<GatewayResult<TabularResult>> first = pool.submit(() -> taskStore.withTaskLock(
                    task.taskId(), SecurityTestSupport.principal(), ignored -> gateway.executeSql(
                            context(task.taskId(), "request-v1"),
                            new SqlQueryRequest("SELECT 1"))));
            assertTrue(firstEnteredExecutor.await(2, TimeUnit.SECONDS));
            policy.publish(v2);
            Future<GatewayResult<TabularResult>> second = pool.submit(() -> {
                secondSubmitted.countDown();
                return taskStore.withTaskLock(
                        task.taskId(), SecurityTestSupport.principal(), ignored -> gateway.executeSql(
                                context(task.taskId(), "request-v2"),
                                new SqlQueryRequest("SELECT 1")));
            });
            assertTrue(secondSubmitted.await(2, TimeUnit.SECONDS));
            assertEquals(1, policy.acquisitions());

            releaseFirst.countDown();
            assertTrue(first.get(2, TimeUnit.SECONDS).success());
            assertTrue(second.get(2, TimeUnit.SECONDS).success());

            assertEquals(1, maxActiveExecutions.get());
            assertEquals(List.of("v1", "v2"),
                    plans.stream().map(plan -> plan.policyVersion().value()).toList());
            assertEquals(2, policy.acquisitions());
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
        }
    }

    private FullChainFixture fullChainFixture(
            Path policyFile,
            List<SecurityAuditEvent> events,
            List<ApprovedQueryPlan> plans) {
        SecurityAuditLogger auditLogger = events::add;
        PolicyEngine policyEngine = yamlEngine(policyFile, auditLogger);
        DefaultSecurityGateway gateway = gateway(
                policyEngine,
                plan -> {
                    plans.add(plan);
                    return GatewayResult.success(new TabularResult("{}"));
                },
                auditLogger);
        ToolExecutor toolExecutor = new ToolExecutor(
                new ToolRegistry(List.of(new ExecuteReadonlySqlTool(gateway))),
                new ObjectMapper(),
                null,
                policyEngine,
                new ExactToolAuthorizer(),
                auditLogger);
        return new FullChainFixture(toolExecutor);
    }

    private DefaultSecurityGateway gateway(
            PolicyEngine policyEngine,
            QueryExecutor queryExecutor,
            SecurityAuditLogger auditLogger) {
        return new DefaultSecurityGateway(
                policyEngine,
                new ExactToolAuthorizer(),
                dataSourceId -> DATA_SOURCE_ID.equals(dataSourceId),
                new ReadonlySqlValidator(mock(SensitiveFieldPolicy.class)),
                queryExecutor,
                plan -> GatewayResult.failure("NOT_USED", "not used"),
                unusedMetadataExecutor(),
                auditLogger,
                new PythonAnalysisProperties(),
                new ChartGenerationProperties());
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

    private YamlPolicyEngine yamlEngine(Path policyFile, SecurityAuditLogger auditLogger) {
        return new YamlPolicyEngine(
                new DefaultResourceLoader(), policyFile.toUri().toString(), auditLogger);
    }

    private SecurityContext context(String taskId, String requestId) {
        return new SecurityContext(
                SecurityTestSupport.principal(), TOOL_NAME, DATA_SOURCE_ID, taskId, requestId);
    }

    private PolicySnapshot snapshot(String version, boolean includeMetadataRead) {
        Set<OperationKind> operations = includeMetadataRead
                ? Set.of(OperationKind.TOOL_EXECUTE, OperationKind.SQL_QUERY,
                        OperationKind.METADATA_READ)
                : Set.of(OperationKind.TOOL_EXECUTE, OperationKind.SQL_QUERY);
        return SecurityTestSupport.snapshot(version, TOOL_NAME, operations);
    }

    private void writePolicy(
            Path policyFile,
            String version,
            String dataSourceAccess,
            boolean includeObserverPrincipal) throws IOException {
        String principals = includeObserverPrincipal
                ? "[development-local, observer]"
                : "[development-local]";
        Files.writeString(policyFile, """
                version: "%s"
                principals: %s
                tools: [execute_readonly_sql]
                datasources:
                  default:
                    access: %s
                    databases: {}
                authorizations:
                  - principal: development-local
                    tool: execute_readonly_sql
                    datasource: default
                    operations: [TOOL_EXECUTE, SQL_QUERY]
                """.formatted(version, principals, dataSourceAccess));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(2, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待并发测试同步点超时");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private record FullChainFixture(ToolExecutor toolExecutor) {
        private ToolResult execute(SecurityContext context, String callId) {
            return toolExecutor.execute(
                    context, callId, TOOL_NAME, "{\"sql\":\"SELECT 1\"}");
        }
    }

    private static final class SwitchablePolicyEngine implements PolicyEngine {
        private final AtomicReference<PolicySnapshot> current;
        private final AtomicInteger acquisitions = new AtomicInteger();

        private SwitchablePolicyEngine(PolicySnapshot initial) {
            this.current = new AtomicReference<>(initial);
        }

        @Override
        public PolicySnapshot acquireSnapshot() {
            acquisitions.incrementAndGet();
            return current.get();
        }

        @Override
        public AuthorizationDecision authorizeDataSource(
                SecurityContext context,
                PolicySnapshot snapshot) {
            if (!snapshot.knowsDataSource(context.dataSourceId())) {
                return AuthorizationDecision.deny(SecurityErrorCode.DATASOURCE_UNKNOWN);
            }
            return snapshot.dataSourceAccess(context.dataSourceId()) == PolicyAccess.ALLOW
                    ? AuthorizationDecision.allow()
                    : AuthorizationDecision.deny(SecurityErrorCode.POLICY_DENIED);
        }

        private void publish(PolicySnapshot snapshot) {
            current.set(snapshot);
        }

        private int acquisitions() {
            return acquisitions.get();
        }
    }
}
