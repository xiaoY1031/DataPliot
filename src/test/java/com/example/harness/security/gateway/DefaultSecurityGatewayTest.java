package com.example.harness.security.gateway;

import com.example.harness.security.AuthorizationDecision;
import com.example.harness.security.OperationKind;
import com.example.harness.security.PolicyAccess;
import com.example.harness.security.PolicyEngine;
import com.example.harness.security.PolicySnapshot;
import com.example.harness.security.PolicyVersion;
import com.example.harness.security.SecurityAccessException;
import com.example.harness.security.SecurityAuditEvent;
import com.example.harness.security.SecurityAuditOutcome;
import com.example.harness.security.SecurityContext;
import com.example.harness.security.SecurityErrorCode;
import com.example.harness.security.SecurityTestSupport;
import com.example.harness.security.ToolAuthorizer;
import com.example.harness.tool.ReadonlySqlValidator;
import com.example.harness.tool.SensitiveFieldPolicy;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class DefaultSecurityGatewayTest {

    private final PolicySnapshot snapshot = snapshot();
    private final SecurityContext context = SecurityTestSupport.context("execute_readonly_sql");
    private final SqlQueryRequest request = new SqlQueryRequest("SELECT 1");

    @Test
    void rejectsMissingContextAndMismatchedToolBeforeExecution() {
        Fixture fixture = fixture();

        GatewayResult<TabularResult> missing = fixture.gateway.executeSql(null, request);
        SecurityContext wrongTool = new SecurityContext(
                context.principal(), "list_tables", context.dataSourceId(),
                context.taskId(), context.requestId());
        GatewayResult<TabularResult> mismatch = fixture.gateway.executeSql(wrongTool, request);

        assertEquals("SECURITY_CONTEXT_REQUIRED", missing.errorCode());
        assertEquals("SECURITY_CONTEXT_MISMATCH", mismatch.errorCode());
        assertEquals(0, fixture.executions.get());
        assertEquals(SecurityAuditOutcome.DENIED, fixture.events.get(0).outcome());
        assertEquals(SecurityAuditOutcome.DENIED, fixture.events.get(1).outcome());
    }

    @Test
    void rejectsToolAuthorizationAndDataSourcePolicyBeforeExecution() {
        Fixture unauthorized = fixture(
                (securityContext, operation, current) -> AuthorizationDecision.deny(
                        SecurityErrorCode.OPERATION_NOT_AUTHORIZED),
                allowPolicy(),
                true,
                event -> { });
        GatewayResult<TabularResult> deniedTool = unauthorized.gateway.executeSql(context, request);

        PolicyEngine deniedPolicy = new PolicyEngine() {
            @Override
            public PolicySnapshot acquireSnapshot() {
                return snapshot;
            }

            @Override
            public AuthorizationDecision authorizeDataSource(
                    SecurityContext securityContext,
                    PolicySnapshot current) {
                return AuthorizationDecision.deny(SecurityErrorCode.RESOURCE_DENIED);
            }
        };
        Fixture deniedResource = fixture(
                allowAuthorizer(), deniedPolicy, true, event -> { });
        GatewayResult<TabularResult> deniedDataSource = deniedResource.gateway.executeSql(
                context, request);

        assertEquals("SECURITY_OPERATION_NOT_AUTHORIZED", deniedTool.errorCode());
        assertEquals("SECURITY_RESOURCE_DENIED", deniedDataSource.errorCode());
        assertEquals(0, unauthorized.executions.get());
        assertEquals(0, deniedResource.executions.get());
    }

    @Test
    void rejectsPolicyFailureInvalidDataSourceAndSqlValidationBeforeExecution() {
        PolicyEngine unavailable = new PolicyEngine() {
            @Override
            public PolicySnapshot acquireSnapshot() {
                throw new SecurityAccessException(SecurityErrorCode.POLICY_UNAVAILABLE);
            }

            @Override
            public AuthorizationDecision authorizeDataSource(
                    SecurityContext securityContext,
                    PolicySnapshot current) {
                throw new AssertionError("不应执行");
            }
        };
        Fixture policyFailure = fixture(
                allowAuthorizer(), unavailable, true, event -> { });
        Fixture unknownDataSource = fixture(
                allowAuthorizer(), allowPolicy(), false, event -> { });
        Fixture invalidSql = fixture();

        assertEquals("SECURITY_POLICY_UNAVAILABLE",
                policyFailure.gateway.executeSql(context, request).errorCode());
        assertEquals("SECURITY_DATASOURCE_UNKNOWN",
                unknownDataSource.gateway.executeSql(context, request).errorCode());
        assertEquals("SQL_SAFETY_REJECTED",
                invalidSql.gateway.executeSql(
                        context, new SqlQueryRequest("DELETE FROM post")).errorCode());
        assertEquals(0, policyFailure.executions.get());
        assertEquals(0, unknownDataSource.executions.get());
        assertEquals(0, invalidSql.executions.get());
    }

    @Test
    void recordsAllowedAndExecutionFailureEvents() {
        Fixture success = fixture();
        GatewayResult<TabularResult> allowed = success.gateway.executeSql(context, request);

        List<SecurityAuditEvent> failures = new ArrayList<>();
        AtomicInteger executions = new AtomicInteger();
        QueryExecutor failedExecutor = plan -> {
            executions.incrementAndGet();
            return GatewayResult.failure("QUERY_TIMEOUT", "查询超时");
        };
        DefaultSecurityGateway failedGateway = gateway(
                allowAuthorizer(), allowPolicy(), true, failedExecutor, failures::add);
        GatewayResult<TabularResult> failed = failedGateway.executeSql(context, request);

        assertTrue(allowed.success());
        assertEquals("{}", allowed.value().json());
        assertEquals(List.of(SecurityAuditOutcome.ALLOWED), success.events.stream()
                .map(SecurityAuditEvent::outcome).toList());
        assertEquals("QUERY_TIMEOUT", failed.errorCode());
        assertEquals(1, executions.get());
        assertEquals(List.of(
                        SecurityAuditOutcome.ALLOWED,
                        SecurityAuditOutcome.EXECUTION_FAILED),
                failures.stream().map(SecurityAuditEvent::outcome).toList());
    }

    @Test
    void auditFailurePreventsExecutionAndResultRelease() {
        AtomicInteger auditCalls = new AtomicInteger();
        AtomicInteger executions = new AtomicInteger();
        DefaultSecurityGateway preExecutionFailure = gateway(
                allowAuthorizer(),
                allowPolicy(),
                true,
                plan -> {
                    executions.incrementAndGet();
                    return GatewayResult.success(new TabularResult("{}"));
                },
                event -> {
                    auditCalls.incrementAndGet();
                    throw new IllegalStateException("audit unavailable");
                });

        GatewayResult<TabularResult> beforeQuery = preExecutionFailure.executeSql(context, request);

        assertEquals("SECURITY_AUDIT_UNAVAILABLE", beforeQuery.errorCode());
        assertEquals(0, executions.get());
        assertEquals(1, auditCalls.get());

        AtomicInteger postAuditCalls = new AtomicInteger();
        DefaultSecurityGateway postExecutionFailure = gateway(
                allowAuthorizer(),
                allowPolicy(),
                true,
                plan -> GatewayResult.failure("QUERY_TIMEOUT", "查询超时"),
                event -> {
                    if (postAuditCalls.incrementAndGet() == 2) {
                        throw new IllegalStateException("audit unavailable");
                    }
                });

        GatewayResult<TabularResult> afterQuery = postExecutionFailure.executeSql(context, request);

        assertEquals("SECURITY_AUDIT_UNAVAILABLE", afterQuery.errorCode());
        assertEquals(2, postAuditCalls.get());
    }

    @Test
    void queryExecutorBoundaryAcceptsOnlyPackagePrivateApprovedPlan() {
        Method executeMethod = QueryExecutor.class.getDeclaredMethods()[0];
        Class<?> planType = executeMethod.getParameterTypes()[0];

        assertEquals(ApprovedQueryPlan.class, planType);
        assertFalse(Modifier.isPublic(planType.getModifiers()));
        assertTrue(java.util.Arrays.stream(planType.getDeclaredConstructors())
                .noneMatch(constructor -> Modifier.isPublic(constructor.getModifiers())));
        assertTrue(java.util.Arrays.stream(QueryExecutor.class.getDeclaredMethods())
                .noneMatch(method -> Set.of(method.getParameterTypes()).contains(String.class)));
    }

    @Test
    void dataSourceRegistryAcceptsOnlyConfiguredLogicalId() {
        DataSource dataSource = mock(DataSource.class);
        ConfiguredDataSourceRegistry registry = new ConfiguredDataSourceRegistry(
                dataSource, "configured-source");

        assertTrue(registry.contains("configured-source"));
        assertFalse(registry.contains("other-source"));
        assertThrows(IllegalArgumentException.class,
                () -> new ConfiguredDataSourceRegistry(
                        dataSource, "jdbc:mysql://attacker/database"));
    }

    private Fixture fixture() {
        List<SecurityAuditEvent> events = new ArrayList<>();
        AtomicInteger executions = new AtomicInteger();
        DefaultSecurityGateway gateway = gateway(
                allowAuthorizer(),
                allowPolicy(),
                true,
                plan -> {
                    executions.incrementAndGet();
                    return GatewayResult.success(new TabularResult("{}"));
                },
                events::add);
        return new Fixture(gateway, executions, events);
    }

    private Fixture fixture(
            ToolAuthorizer authorizer,
            PolicyEngine policyEngine,
            boolean hasDataSource,
            com.example.harness.security.SecurityAuditLogger auditLogger) {
        List<SecurityAuditEvent> events = new ArrayList<>();
        AtomicInteger executions = new AtomicInteger();
        DefaultSecurityGateway gateway = gateway(
                authorizer,
                policyEngine,
                hasDataSource,
                plan -> {
                    executions.incrementAndGet();
                    return GatewayResult.success(new TabularResult("{}"));
                },
                event -> {
                    events.add(event);
                    auditLogger.record(event);
                });
        return new Fixture(gateway, executions, events);
    }

    private DefaultSecurityGateway gateway(
            ToolAuthorizer authorizer,
            PolicyEngine policyEngine,
            boolean hasDataSource,
            QueryExecutor executor,
            com.example.harness.security.SecurityAuditLogger auditLogger) {
        DataSourceRegistry registry = dataSourceId -> hasDataSource;
        return new DefaultSecurityGateway(
                policyEngine,
                authorizer,
                registry,
                new ReadonlySqlValidator(mock(SensitiveFieldPolicy.class)),
                executor,
                auditLogger);
    }

    private ToolAuthorizer allowAuthorizer() {
        return (securityContext, operation, current) -> {
            assertEquals(OperationKind.SQL_QUERY, operation);
            return AuthorizationDecision.allow();
        };
    }

    private PolicyEngine allowPolicy() {
        return new PolicyEngine() {
            @Override
            public PolicySnapshot acquireSnapshot() {
                return snapshot;
            }

            @Override
            public AuthorizationDecision authorizeDataSource(
                    SecurityContext securityContext,
                    PolicySnapshot current) {
                return AuthorizationDecision.allow();
            }
        };
    }

    private PolicySnapshot snapshot() {
        try {
            Constructor<PolicySnapshot> constructor = PolicySnapshot.class.getDeclaredConstructor(
                    PolicyVersion.class, Set.class, Set.class, Map.class, Set.class, Instant.class);
            constructor.setAccessible(true);
            return constructor.newInstance(
                    new PolicyVersion("gateway-test"),
                    Set.of("development-local"),
                    Set.of("execute_readonly_sql"),
                    Map.of("default", PolicyAccess.ALLOW),
                    Set.of(),
                    Instant.now());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private record Fixture(
            DefaultSecurityGateway gateway,
            AtomicInteger executions,
            List<SecurityAuditEvent> events) {
    }
}
