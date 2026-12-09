package com.example.harness.security.gateway;

import com.example.harness.security.ExactToolAuthorizer;
import com.example.harness.security.PolicyEngine;
import com.example.harness.security.SecurityAuditEvent;
import com.example.harness.security.SecurityContext;
import com.example.harness.security.SecurityTestSupport;
import com.example.harness.security.YamlPolicyEngine;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class SecurityGatewayPrincipalIsolationTest {

    private static final String SQL_TOOL = "execute_readonly_sql";
    private static final String METADATA_TOOL = "list_tables";
    private static final String SOURCE_A = "source-a";
    private static final String SOURCE_B = "source-b";
    private static final String UNREGISTERED_SOURCE = "source-unregistered";

    @TempDir
    Path tempDir;

    @Test
    void principalsCanAccessOnlyTheirAuthorizedDataSourcesAcrossSqlAndMetadata()
            throws IOException {
        Fixture fixture = fixture();

        GatewayResult<TabularResult> sqlA = fixture.gateway().executeSql(
                context("principal-a", SQL_TOOL, SOURCE_A, "task-a"),
                new SqlQueryRequest("SELECT 1"));
        GatewayResult<TabularResult> sqlB = fixture.gateway().executeSql(
                context("principal-b", SQL_TOOL, SOURCE_B, "task-b"),
                new SqlQueryRequest("SELECT 1"));
        GatewayResult<TabularResult> sqlACross = fixture.gateway().executeSql(
                context("principal-a", SQL_TOOL, SOURCE_B, "task-a-cross"),
                new SqlQueryRequest("SELECT 1"));
        GatewayResult<TabularResult> sqlBCross = fixture.gateway().executeSql(
                context("principal-b", SQL_TOOL, SOURCE_A, "task-b-cross"),
                new SqlQueryRequest("SELECT 1"));

        GatewayResult<MetadataResult> metadataA = fixture.gateway().readMetadata(
                context("principal-a", METADATA_TOOL, SOURCE_A, "task-meta-a"),
                MetadataRequest.listTables());
        GatewayResult<MetadataResult> metadataB = fixture.gateway().readMetadata(
                context("principal-b", METADATA_TOOL, SOURCE_B, "task-meta-b"),
                MetadataRequest.listTables());
        GatewayResult<MetadataResult> metadataACross = fixture.gateway().readMetadata(
                context("principal-a", METADATA_TOOL, SOURCE_B, "task-meta-a-cross"),
                MetadataRequest.listTables());
        GatewayResult<MetadataResult> metadataBCross = fixture.gateway().readMetadata(
                context("principal-b", METADATA_TOOL, SOURCE_A, "task-meta-b-cross"),
                MetadataRequest.listTables());

        assertTrue(sqlA.success());
        assertTrue(sqlA.value().json().contains(SOURCE_A));
        assertTrue(sqlB.success());
        assertTrue(sqlB.value().json().contains(SOURCE_B));
        assertEquals("SECURITY_POLICY_DENIED", sqlACross.errorCode());
        assertEquals("SECURITY_POLICY_DENIED", sqlBCross.errorCode());
        assertEquals(2, fixture.queryExecutions().get());
        assertEquals(Set.of(SOURCE_A, SOURCE_B), fixture.queryPlans().stream()
                .map(ApprovedQueryPlan::dataSourceId).collect(java.util.stream.Collectors.toSet()));

        assertTrue(metadataA.success());
        assertTrue(metadataA.value().json().contains(SOURCE_A));
        assertTrue(metadataB.success());
        assertTrue(metadataB.value().json().contains(SOURCE_B));
        assertEquals("SECURITY_POLICY_DENIED", metadataACross.errorCode());
        assertEquals("SECURITY_POLICY_DENIED", metadataBCross.errorCode());
        assertEquals(2, fixture.metadataExecutions().get());
        assertEquals(Set.of(SOURCE_A, SOURCE_B), fixture.metadataPlans().stream()
                .map(ApprovedMetadataPlan::dataSourceId).collect(java.util.stream.Collectors.toSet()));
    }

    @Test
    void unknownUnregisteredAndJdbcDataSourceIdsFailBeforeDatabaseExecution()
            throws IOException {
        Fixture fixture = fixture();

        GatewayResult<TabularResult> unknown = fixture.gateway().executeSql(
                context("principal-a", SQL_TOOL, "source-missing", "task-unknown"),
                new SqlQueryRequest("SELECT 1"));
        GatewayResult<TabularResult> unregistered = fixture.gateway().executeSql(
                context("principal-a", SQL_TOOL, UNREGISTERED_SOURCE, "task-unregistered"),
                new SqlQueryRequest("SELECT 1"));

        assertEquals("SECURITY_DATASOURCE_UNKNOWN", unknown.errorCode());
        assertEquals("SECURITY_DATASOURCE_UNKNOWN", unregistered.errorCode());
        assertEquals(0, fixture.queryExecutions().get());
        assertThrows(IllegalArgumentException.class, () -> new SecurityContext(
                SecurityTestSupport.principal("principal-a"),
                SQL_TOOL,
                "jdbc:mysql://attacker.example/other",
                "task-jdbc",
                "request-jdbc"));
    }

    @Test
    void modelArgumentsCannotReplaceTheTrustedDataSource() throws IOException {
        Fixture fixture = fixture();
        ToolExecutor executor = new ToolExecutor(
                new ToolRegistry(List.of(new ExecuteReadonlySqlTool(fixture.gateway()))),
                new ObjectMapper(),
                null,
                fixture.policyEngine(),
                new ExactToolAuthorizer(),
                fixture.events()::add);

        ToolResult result = executor.execute(
                context("principal-a", SQL_TOOL, SOURCE_A, "task-argument-tamper"),
                "call-tamper",
                SQL_TOOL,
                "{\"sql\":\"SELECT 1\",\"dataSourceId\":\"source-b\"}");

        assertFalse(result.success());
        assertEquals("INVALID_ARGUMENTS", result.errorCode());
        assertEquals(0, fixture.queryExecutions().get());
    }

    @Test
    void concurrentPrincipalsKeepContextResultsAndAuditTaskIdsSeparated()
            throws Exception {
        PolicyEngine policyEngine = policyEngine();
        List<SecurityAuditEvent> events = new CopyOnWriteArrayList<>();
        List<ApprovedQueryPlan> plans = new CopyOnWriteArrayList<>();
        CountDownLatch bothExecuting = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        DefaultSecurityGateway gateway = gateway(
                policyEngine,
                plan -> {
                    plans.add(plan);
                    bothExecuting.countDown();
                    await(release);
                    return GatewayResult.success(new TabularResult(
                            "{\"source\":\"" + plan.dataSourceId() + "\"}"));
                },
                unusedMetadataExecutor(),
                events);
        ExecutorService workers = Executors.newFixedThreadPool(2);

        try {
            Future<GatewayResult<TabularResult>> resultA = workers.submit(() -> gateway.executeSql(
                    context("principal-a", SQL_TOOL, SOURCE_A, "concurrent-task-a"),
                    new SqlQueryRequest("SELECT 1")));
            Future<GatewayResult<TabularResult>> resultB = workers.submit(() -> gateway.executeSql(
                    context("principal-b", SQL_TOOL, SOURCE_B, "concurrent-task-b"),
                    new SqlQueryRequest("SELECT 1")));

            assertTrue(bothExecuting.await(2, TimeUnit.SECONDS));
            release.countDown();
            assertEquals("{\"source\":\"source-a\"}",
                    resultA.get(2, TimeUnit.SECONDS).value().json());
            assertEquals("{\"source\":\"source-b\"}",
                    resultB.get(2, TimeUnit.SECONDS).value().json());
            assertEquals(Set.of(SOURCE_A, SOURCE_B), plans.stream()
                    .map(ApprovedQueryPlan::dataSourceId)
                    .collect(java.util.stream.Collectors.toSet()));
            assertEquals(Set.of("concurrent-task-a", "concurrent-task-b"), events.stream()
                    .map(SecurityAuditEvent::taskId)
                    .collect(java.util.stream.Collectors.toSet()));
            assertTrue(events.stream().allMatch(SecurityAuditEvent::authorized));
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    private Fixture fixture() throws IOException {
        PolicyEngine policyEngine = policyEngine();
        AtomicInteger queryExecutions = new AtomicInteger();
        AtomicInteger metadataExecutions = new AtomicInteger();
        List<ApprovedQueryPlan> queryPlans = new CopyOnWriteArrayList<>();
        List<ApprovedMetadataPlan> metadataPlans = new CopyOnWriteArrayList<>();
        List<SecurityAuditEvent> events = new CopyOnWriteArrayList<>();
        MetadataExecutor metadataExecutor = new MetadataExecutor() {
            @Override
            public GatewayResult<MetadataResult> execute(ApprovedMetadataPlan plan) {
                metadataExecutions.incrementAndGet();
                metadataPlans.add(plan);
                return GatewayResult.success(new MetadataResult(
                        "{\"source\":\"" + plan.dataSourceId() + "\"}"));
            }

            @Override
            public GatewayResult<SampleQueryPreparation> prepareSample(ApprovedSamplePlan plan) {
                return GatewayResult.failure("NOT_USED", "not used");
            }
        };
        DefaultSecurityGateway gateway = gateway(
                policyEngine,
                plan -> {
                    queryExecutions.incrementAndGet();
                    queryPlans.add(plan);
                    return GatewayResult.success(new TabularResult(
                            "{\"source\":\"" + plan.dataSourceId() + "\"}"));
                },
                metadataExecutor,
                events);
        return new Fixture(
                gateway, policyEngine, queryExecutions, metadataExecutions,
                queryPlans, metadataPlans, events);
    }

    private DefaultSecurityGateway gateway(
            PolicyEngine policyEngine,
            QueryExecutor queryExecutor,
            MetadataExecutor metadataExecutor,
            List<SecurityAuditEvent> events) {
        return new DefaultSecurityGateway(
                policyEngine,
                new ExactToolAuthorizer(),
                dataSourceId -> Set.of(SOURCE_A, SOURCE_B).contains(dataSourceId),
                new ReadonlySqlValidator(mock(SensitiveFieldPolicy.class)),
                queryExecutor,
                plan -> GatewayResult.failure("NOT_USED", "not used"),
                metadataExecutor,
                events::add,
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

    private PolicyEngine policyEngine() throws IOException {
        Path policyFile = tempDir.resolve("principal-isolation-" + System.nanoTime() + ".yml");
        Files.writeString(policyFile, """
                version: permission-isolation-v1
                principals: [principal-a, principal-b]
                tools: [execute_readonly_sql, list_tables]
                datasources:
                  source-a: {access: ALLOW}
                  source-b: {access: ALLOW}
                  source-unregistered: {access: ALLOW}
                authorizations:
                  - principal: principal-a
                    tool: execute_readonly_sql
                    datasource: source-a
                    operations: [TOOL_EXECUTE, SQL_QUERY]
                  - principal: principal-a
                    tool: execute_readonly_sql
                    datasource: source-unregistered
                    operations: [TOOL_EXECUTE, SQL_QUERY]
                  - principal: principal-b
                    tool: execute_readonly_sql
                    datasource: source-b
                    operations: [TOOL_EXECUTE, SQL_QUERY]
                  - principal: principal-a
                    tool: list_tables
                    datasource: source-a
                    operations: [TOOL_EXECUTE, METADATA_READ]
                  - principal: principal-b
                    tool: list_tables
                    datasource: source-b
                    operations: [TOOL_EXECUTE, METADATA_READ]
                """);
        return new YamlPolicyEngine(
                new DefaultResourceLoader(), policyFile.toUri().toString());
    }

    private SecurityContext context(
            String principalId,
            String toolName,
            String dataSourceId,
            String taskId) {
        return new SecurityContext(
                SecurityTestSupport.principal(principalId),
                toolName,
                dataSourceId,
                taskId,
                "request-" + taskId);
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

    private record Fixture(
            DefaultSecurityGateway gateway,
            PolicyEngine policyEngine,
            AtomicInteger queryExecutions,
            AtomicInteger metadataExecutions,
            List<ApprovedQueryPlan> queryPlans,
            List<ApprovedMetadataPlan> metadataPlans,
            List<SecurityAuditEvent> events) {
    }
}
