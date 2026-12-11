package com.example.harness.security.gateway;

import com.example.harness.security.AuthorizationDecision;
import com.example.harness.security.ExactToolAuthorizer;
import com.example.harness.security.OperationKind;
import com.example.harness.security.PolicyAccess;
import com.example.harness.security.PolicyEngine;
import com.example.harness.security.PolicySnapshot;
import com.example.harness.security.SecurityAuditEvent;
import com.example.harness.security.SecurityAuditStage;
import com.example.harness.security.SecurityContext;
import com.example.harness.security.SecurityErrorCode;
import com.example.harness.security.SecurityTestSupport;
import com.example.harness.security.SnapshotId;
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

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class SecurityGatewayAuthorizationConsistencyTest {

    private static final String TOOL_NAME = "execute_readonly_sql";

    @Test
    void cannotCombineToolExecuteFromV1WithSqlQueryFromV2() {
        PolicySnapshot v1 = snapshot("v1", OperationKind.TOOL_EXECUTE);
        PolicySnapshot v2 = snapshot("v2", OperationKind.SQL_QUERY);

        RaceFixture fixture = fixture(v1, v2);
        ToolResult result = fixture.execute();

        assertEquals("SECURITY_POLICY_DENIED", result.errorCode());
        assertEquals(2, fixture.policyAcquisitions());
        assertEquals(0, fixture.databaseExecutionCount());
        assertEquals(SecurityAuditStage.TOOL_ENTRY, fixture.events().get(0).stage());
        assertEquals(SecurityAuditStage.GATEWAY_DATABASE, fixture.events().get(1).stage());
        assertEquals("race-task", fixture.events().get(1).taskId());
    }

    @Test
    void cannotCombineToolExecuteFromV2WithSqlQueryFromV1AfterVersionRegression() {
        PolicySnapshot v2 = snapshot("v2", OperationKind.TOOL_EXECUTE);
        PolicySnapshot v1 = snapshot("v1", OperationKind.SQL_QUERY);

        RaceFixture fixture = fixture(v2, v1);
        ToolResult result = fixture.execute();

        assertEquals("SECURITY_POLICY_DENIED", result.errorCode());
        assertEquals(2, fixture.policyAcquisitions());
        assertEquals(0, fixture.databaseExecutionCount());
        assertEquals(SecurityAuditStage.TOOL_ENTRY, fixture.events().get(0).stage());
        assertEquals(SecurityAuditStage.GATEWAY_DATABASE, fixture.events().get(1).stage());
    }

    @Test
    void gatewayExecutesOnlyWhenItsSingleSnapshotAllowsBothOperations() {
        PolicySnapshot entrySnapshot = snapshot("entry-v1", OperationKind.TOOL_EXECUTE);
        PolicySnapshot gatewaySnapshot = snapshot(
                "gateway-v2", OperationKind.TOOL_EXECUTE, OperationKind.SQL_QUERY);

        RaceFixture fixture = fixture(entrySnapshot, gatewaySnapshot);
        ToolResult result = fixture.execute();

        assertTrue(result.success(), result.toModelContent());
        assertEquals(2, fixture.policyAcquisitions());
        assertEquals(1, fixture.databaseExecutionCount());
        assertEquals("gateway-v2", fixture.executedPolicyVersionValue());
        assertEquals(gatewaySnapshot.snapshotId(), fixture.executedSnapshotIdValue());
        assertNotEquals(entrySnapshot.snapshotId(), fixture.executedSnapshotIdValue());
        assertEquals(List.of(
                        SecurityAuditStage.TOOL_ENTRY,
                        SecurityAuditStage.GATEWAY_DATABASE,
                        SecurityAuditStage.GATEWAY_DATABASE_EXECUTION,
                        SecurityAuditStage.TOOL_COMPLETION),
                fixture.events().stream().map(SecurityAuditEvent::stage).toList());
        assertTrue(fixture.events().stream()
                .allMatch(event -> "race-task".equals(event.taskId())));
        assertEquals(entrySnapshot.snapshotId().value(), fixture.events().get(0).snapshotId());
        assertEquals(gatewaySnapshot.snapshotId().value(), fixture.events().get(1).snapshotId());
        assertEquals(gatewaySnapshot.snapshotId().value(), fixture.events().get(2).snapshotId());
        assertEquals(entrySnapshot.snapshotId().value(), fixture.events().get(3).snapshotId());
    }

    private RaceFixture fixture(
            PolicySnapshot toolExecutorSnapshot,
            PolicySnapshot gatewaySnapshot) {
        SequentialPolicyEngine policyEngine = new SequentialPolicyEngine(
                toolExecutorSnapshot, gatewaySnapshot);
        AtomicInteger databaseExecutions = new AtomicInteger();
        AtomicReference<String> executedPolicyVersion = new AtomicReference<>();
        AtomicReference<SnapshotId> executedSnapshotId = new AtomicReference<>();
        List<SecurityAuditEvent> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        DefaultSecurityGateway gateway = new DefaultSecurityGateway(
                policyEngine,
                new ExactToolAuthorizer(),
                dataSourceId -> "default".equals(dataSourceId),
                new ReadonlySqlValidator(mock(SensitiveFieldPolicy.class)),
                plan -> {
                    databaseExecutions.incrementAndGet();
                    executedPolicyVersion.set(plan.policyVersion().value());
                    executedSnapshotId.set(plan.snapshotId());
                    return GatewayResult.success(new TabularResult("{}"));
                },
                plan -> GatewayResult.failure("NOT_USED", "not used"),
                new MetadataExecutor() {
                    @Override
                    public GatewayResult<MetadataResult> execute(ApprovedMetadataPlan plan) {
                        return GatewayResult.failure("NOT_USED", "not used");
                    }

                    @Override
                    public GatewayResult<SampleQueryPreparation> prepareSample(
                            ApprovedSamplePlan plan) {
                        return GatewayResult.failure("NOT_USED", "not used");
                    }
                },
                events::add,
                new PythonAnalysisProperties(),
                new ChartGenerationProperties());
        ToolExecutor toolExecutor = new ToolExecutor(
                new ToolRegistry(List.of(new ExecuteReadonlySqlTool(gateway))),
                new ObjectMapper(),
                null,
                policyEngine,
                new ExactToolAuthorizer(),
                events::add);
        return new RaceFixture(
                toolExecutor,
                policyEngine,
                databaseExecutions,
                executedPolicyVersion,
                executedSnapshotId,
                events);
    }

    private PolicySnapshot snapshot(String version, OperationKind... operations) {
        return SecurityTestSupport.snapshot(version, TOOL_NAME, Set.of(operations));
    }

    private static final class SequentialPolicyEngine implements PolicyEngine {

        private final List<PolicySnapshot> snapshots;
        private final AtomicInteger acquisitions = new AtomicInteger();

        private SequentialPolicyEngine(PolicySnapshot... snapshots) {
            this.snapshots = List.of(snapshots);
        }

        @Override
        public PolicySnapshot acquireSnapshot() {
            int index = acquisitions.getAndIncrement();
            return snapshots.get(Math.min(index, snapshots.size() - 1));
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
    }

    private record RaceFixture(
            ToolExecutor toolExecutor,
            SequentialPolicyEngine policyEngine,
            AtomicInteger databaseExecutions,
            AtomicReference<String> executedPolicyVersion,
            AtomicReference<SnapshotId> executedSnapshotId,
            List<SecurityAuditEvent> events) {

        private ToolResult execute() {
            return toolExecutor.execute(
                    new SecurityContext(
                            SecurityTestSupport.principal(),
                            TOOL_NAME,
                            "default",
                            "race-task",
                            "race-request"),
                    "race-call",
                    TOOL_NAME,
                    "{\"sql\":\"SELECT 1\"}");
        }

        private int policyAcquisitions() {
            return policyEngine.acquisitions.get();
        }

        private int databaseExecutionCount() {
            return databaseExecutions.get();
        }

        private String executedPolicyVersionValue() {
            return executedPolicyVersion.get();
        }

        private SnapshotId executedSnapshotIdValue() {
            return executedSnapshotId.get();
        }
    }
}
