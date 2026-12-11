package com.example.harness.security.gateway;

import com.example.harness.security.AuthorizationDecision;
import com.example.harness.security.ExactToolAuthorizer;
import com.example.harness.security.OperationKind;
import com.example.harness.security.PolicyAccess;
import com.example.harness.security.PolicyEngine;
import com.example.harness.security.PolicySnapshot;
import com.example.harness.security.PolicyVersion;
import com.example.harness.security.SecurityAccessException;
import com.example.harness.security.SecurityAuditEvent;
import com.example.harness.security.SecurityAuditOutcome;
import com.example.harness.security.SecurityAuditStage;
import com.example.harness.security.SecurityContext;
import com.example.harness.security.SecurityErrorCode;
import com.example.harness.security.SecurityTestSupport;
import com.example.harness.security.ToolAuthorizer;
import com.example.harness.tool.ChartGenerationProperties;
import com.example.harness.tool.DatabaseToolProperties;
import com.example.harness.tool.PythonAnalysisProperties;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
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
    void auditEventsCarryToolCallIdFromSecurityContext() {
        Fixture fixture = fixture();
        SecurityContext correlated = context.withToolCallId("call-gateway");

        GatewayResult<TabularResult> result = fixture.gateway.executeSql(correlated, request);

        assertTrue(result.success());
        assertEquals(
                List.of("call-gateway", "call-gateway"),
                fixture.events.stream().map(SecurityAuditEvent::toolCallId).toList());
    }

    @Test
    void rejectsToolAuthorizationAndDataSourcePolicyBeforeExecution() {
        Fixture unauthorized = fixture(
                (securityContext, operation, current) -> AuthorizationDecision.deny(
                        SecurityErrorCode.POLICY_DENIED),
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
                return AuthorizationDecision.deny(SecurityErrorCode.POLICY_DENIED);
            }
        };
        Fixture deniedResource = fixture(
                allowAuthorizer(), deniedPolicy, true, event -> { });
        GatewayResult<TabularResult> deniedDataSource = deniedResource.gateway.executeSql(
                context, request);

        assertEquals("SECURITY_POLICY_DENIED", deniedTool.errorCode());
        assertEquals("SECURITY_POLICY_DENIED", deniedDataSource.errorCode());
        assertEquals(0, unauthorized.executions.get());
        assertEquals(0, deniedResource.executions.get());
    }

    @Test
    void completeSqlAuthorizationUsesOneSnapshotAndBindsPlanVersion() {
        PolicySnapshot current = SecurityTestSupport.snapshot(
                "consistent-v1",
                "execute_readonly_sql",
                Set.of(OperationKind.TOOL_EXECUTE, OperationKind.SQL_QUERY));
        AtomicInteger acquisitions = new AtomicInteger();
        PolicyEngine policy = fixedPolicy(current, acquisitions);
        List<OperationKind> operations = new ArrayList<>();
        List<PolicySnapshot> checkedSnapshots = new ArrayList<>();
        ExactToolAuthorizer exact = new ExactToolAuthorizer();
        ToolAuthorizer authorizer = (securityContext, operation, checked) -> {
            operations.add(operation);
            checkedSnapshots.add(checked);
            return exact.authorize(securityContext, operation, checked);
        };
        AtomicReference<ApprovedQueryPlan> approved = new AtomicReference<>();
        DefaultSecurityGateway gateway = gateway(
                authorizer,
                policy,
                true,
                plan -> {
                    approved.set(plan);
                    return GatewayResult.success(new TabularResult("{}"));
                },
                event -> { });

        GatewayResult<TabularResult> result = gateway.executeSql(context, request);

        assertTrue(result.success());
        assertEquals(1, acquisitions.get());
        assertEquals(List.of(OperationKind.TOOL_EXECUTE, OperationKind.SQL_QUERY), operations);
        assertEquals(2, checkedSnapshots.size());
        assertSame(current, checkedSnapshots.get(0));
        assertSame(current, checkedSnapshots.get(1));
        assertEquals("consistent-v1", approved.get().policyVersion().value());
        assertEquals(current.snapshotId(), approved.get().snapshotId());
    }

    @Test
    void consecutiveRequestsBindEachPlanToItsOwnSnapshotIdentity() {
        PolicySnapshot first = SecurityTestSupport.snapshot(
                "request-v1", "execute_readonly_sql",
                Set.of(OperationKind.TOOL_EXECUTE, OperationKind.SQL_QUERY));
        PolicySnapshot second = SecurityTestSupport.snapshot(
                "request-v2", "execute_readonly_sql",
                Set.of(OperationKind.TOOL_EXECUTE, OperationKind.SQL_QUERY,
                        OperationKind.METADATA_READ));
        AtomicInteger acquisitions = new AtomicInteger();
        PolicyEngine policy = new PolicyEngine() {
            @Override
            public PolicySnapshot acquireSnapshot() {
                return acquisitions.getAndIncrement() == 0 ? first : second;
            }

            @Override
            public AuthorizationDecision authorizeDataSource(
                    SecurityContext securityContext,
                    PolicySnapshot current) {
                return AuthorizationDecision.allow();
            }
        };
        List<ApprovedQueryPlan> plans = new ArrayList<>();
        DefaultSecurityGateway gateway = gateway(
                new ExactToolAuthorizer(), policy, true,
                plan -> {
                    plans.add(plan);
                    return GatewayResult.success(new TabularResult("{}"));
                },
                event -> { });

        assertTrue(gateway.executeSql(context, request).success());
        assertTrue(gateway.executeSql(context, request).success());

        assertEquals(List.of(first.version(), second.version()),
                plans.stream().map(ApprovedQueryPlan::policyVersion).toList());
        assertEquals(List.of(first.snapshotId(), second.snapshotId()),
                plans.stream().map(ApprovedQueryPlan::snapshotId).toList());
        assertNotEquals(plans.get(0).snapshotId(), plans.get(1).snapshotId());
    }

    @Test
    void denialOfEitherSqlPermissionPreventsApprovedPlanAndExecution() {
        AtomicInteger executions = new AtomicInteger();
        ExactToolAuthorizer exact = new ExactToolAuthorizer();
        DefaultSecurityGateway missingToolEntry = gateway(
                exact,
                fixedPolicy(SecurityTestSupport.snapshot(
                        "sql-only",
                        "execute_readonly_sql",
                        Set.of(OperationKind.SQL_QUERY)), new AtomicInteger()),
                true,
                plan -> {
                    executions.incrementAndGet();
                    return GatewayResult.success(new TabularResult("{}"));
                },
                event -> { });
        DefaultSecurityGateway missingSqlOperation = gateway(
                exact,
                fixedPolicy(SecurityTestSupport.snapshot(
                        "tool-only",
                        "execute_readonly_sql",
                        Set.of(OperationKind.TOOL_EXECUTE)), new AtomicInteger()),
                true,
                plan -> {
                    executions.incrementAndGet();
                    return GatewayResult.success(new TabularResult("{}"));
                },
                event -> { });

        GatewayResult<TabularResult> toolDenied = missingToolEntry.executeSql(context, request);
        GatewayResult<TabularResult> sqlDenied = missingSqlOperation.executeSql(context, request);

        assertEquals("SECURITY_POLICY_DENIED", toolDenied.errorCode());
        assertEquals("SECURITY_POLICY_DENIED", sqlDenied.errorCode());
        assertEquals(0, executions.get());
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
    void authorizationInfrastructureFailuresAreStableAuditedAndNeverExecute() {
        AtomicInteger executions = new AtomicInteger();
        List<SecurityAuditEvent> dataSourceEvents = new ArrayList<>();
        PolicyEngine dataSourceFailure = new PolicyEngine() {
            @Override
            public PolicySnapshot acquireSnapshot() {
                return snapshot;
            }

            @Override
            public AuthorizationDecision authorizeDataSource(
                    SecurityContext securityContext,
                    PolicySnapshot current) {
                throw new IllegalStateException("jdbc:mysql://secret-host/password");
            }
        };
        DefaultSecurityGateway dataSourceGateway = gateway(
                allowAuthorizer(),
                dataSourceFailure,
                true,
                plan -> {
                    executions.incrementAndGet();
                    return GatewayResult.success(new TabularResult("{}"));
                },
                dataSourceEvents::add);

        GatewayResult<TabularResult> dataSourceResult = dataSourceGateway.executeSql(
                context, request);

        assertEquals("SECURITY_AUTHORIZATION_FAILED", dataSourceResult.errorCode());
        assertFalse(dataSourceResult.message().contains("secret-host"));
        assertEquals(0, executions.get());
        assertEquals(1, dataSourceEvents.size());
        assertEquals(SecurityAuditOutcome.DENIED, dataSourceEvents.get(0).outcome());
        assertEquals("SECURITY_AUTHORIZATION_FAILED", dataSourceEvents.get(0).errorCode());
        assertEquals("gateway-test", dataSourceEvents.get(0).policyVersion());
        assertEquals(context.taskId(), dataSourceEvents.get(0).taskId());
        assertEquals(context.requestId(), dataSourceEvents.get(0).requestId());
        assertEquals(SecurityAuditStage.GATEWAY_DATABASE, dataSourceEvents.get(0).stage());

        List<SecurityAuditEvent> authorizerEvents = new ArrayList<>();
        DefaultSecurityGateway authorizerGateway = gateway(
                (securityContext, operation, current) -> {
                    throw new IllegalStateException("internal policy detail");
                },
                allowPolicy(),
                true,
                plan -> {
                    executions.incrementAndGet();
                    return GatewayResult.success(new TabularResult("{}"));
                },
                authorizerEvents::add);

        GatewayResult<TabularResult> authorizerResult = authorizerGateway.executeSql(
                context, request);

        assertEquals("SECURITY_AUTHORIZATION_FAILED", authorizerResult.errorCode());
        assertFalse(authorizerResult.message().contains("internal policy detail"));
        assertEquals(0, executions.get());
        assertEquals("SECURITY_AUTHORIZATION_FAILED", authorizerEvents.get(0).errorCode());
        assertEquals(OperationKind.TOOL_EXECUTE, authorizerEvents.get(0).operationKind());
        assertEquals(context.taskId(), authorizerEvents.get(0).taskId());
        assertEquals(SecurityAuditStage.GATEWAY_DATABASE, authorizerEvents.get(0).stage());
    }

    @Test
    void policyProviderAndConfigurationFailuresHaveDistinctAuditedErrors() {
        AtomicInteger executions = new AtomicInteger();
        List<SecurityAuditEvent> unavailableEvents = new ArrayList<>();
        PolicyEngine unavailable = throwingPolicy(new IllegalStateException("provider offline"));
        DefaultSecurityGateway unavailableGateway = gateway(
                allowAuthorizer(), unavailable, true,
                plan -> {
                    executions.incrementAndGet();
                    return GatewayResult.success(new TabularResult("{}"));
                },
                unavailableEvents::add);

        GatewayResult<TabularResult> unavailableResult = unavailableGateway.executeSql(
                context, request);

        assertEquals("SECURITY_POLICY_UNAVAILABLE", unavailableResult.errorCode());
        assertEquals("SECURITY_POLICY_UNAVAILABLE", unavailableEvents.get(0).errorCode());
        assertEquals("unavailable", unavailableEvents.get(0).policyVersion());

        List<SecurityAuditEvent> invalidEvents = new ArrayList<>();
        PolicyEngine invalid = throwingPolicy(
                new SecurityAccessException(SecurityErrorCode.POLICY_INVALID));
        DefaultSecurityGateway invalidGateway = gateway(
                allowAuthorizer(), invalid, true,
                plan -> {
                    executions.incrementAndGet();
                    return GatewayResult.success(new TabularResult("{}"));
                },
                invalidEvents::add);

        GatewayResult<TabularResult> invalidResult = invalidGateway.executeSql(context, request);

        assertEquals("SECURITY_POLICY_INVALID", invalidResult.errorCode());
        assertEquals("SECURITY_POLICY_INVALID", invalidEvents.get(0).errorCode());
        assertEquals(0, executions.get());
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
        assertEquals(List.of(
                        SecurityAuditOutcome.ALLOWED,
                        SecurityAuditOutcome.ALLOWED), success.events.stream()
                .map(SecurityAuditEvent::outcome).toList());
        assertEquals("QUERY_TIMEOUT", failed.errorCode());
        assertEquals(1, executions.get());
        assertEquals(List.of(
                        SecurityAuditOutcome.ALLOWED,
                        SecurityAuditOutcome.EXECUTION_FAILED),
                failures.stream().map(SecurityAuditEvent::outcome).toList());
    }

    @Test
    void auditFailurePreventsExecutionAndPostExecutionResultRelease() {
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
        AtomicInteger postExecutions = new AtomicInteger();
        DefaultSecurityGateway postExecutionFailure = gateway(
                allowAuthorizer(),
                allowPolicy(),
                true,
                plan -> {
                    postExecutions.incrementAndGet();
                    return GatewayResult.success(new TabularResult("{\"sensitive\":true}"));
                },
                event -> {
                    if (postAuditCalls.incrementAndGet() == 2) {
                        throw new IllegalStateException("audit unavailable");
                    }
                });

        GatewayResult<TabularResult> afterQuery = postExecutionFailure.executeSql(context, request);

        assertEquals("SECURITY_AUDIT_COMPLETION_UNAVAILABLE", afterQuery.errorCode());
        assertFalse(afterQuery.success());
        assertEquals(null, afterQuery.value());
        assertEquals(1, postExecutions.get());
        assertEquals(2, postAuditCalls.get());

        AtomicInteger failedAuditCalls = new AtomicInteger();
        AtomicInteger failedExecutions = new AtomicInteger();
        DefaultSecurityGateway failedExecutionAndAudit = gateway(
                allowAuthorizer(),
                allowPolicy(),
                true,
                plan -> {
                    failedExecutions.incrementAndGet();
                    return GatewayResult.failure("QUERY_TIMEOUT", "查询超时");
                },
                event -> {
                    if (failedAuditCalls.incrementAndGet() == 2) {
                        throw new IllegalStateException("audit unavailable");
                    }
                });

        GatewayResult<TabularResult> failedResult =
                failedExecutionAndAudit.executeSql(context, request);

        assertEquals("SECURITY_AUDIT_COMPLETION_UNAVAILABLE", failedResult.errorCode());
        assertEquals(1, failedExecutions.get());
        assertEquals(2, failedAuditCalls.get());
    }

    @Test
    void deniedAuditFailurePreservesOriginalDenialAndNeverExecutes() {
        AtomicInteger executions = new AtomicInteger();
        AtomicInteger auditCalls = new AtomicInteger();
        DefaultSecurityGateway gateway = gateway(
                (securityContext, operation, current) -> AuthorizationDecision.deny(
                        SecurityErrorCode.POLICY_DENIED),
                allowPolicy(),
                true,
                plan -> {
                    executions.incrementAndGet();
                    return GatewayResult.success(new TabularResult("{}"));
                },
                event -> {
                    auditCalls.incrementAndGet();
                    throw new IllegalStateException("audit offline");
                });

        GatewayResult<TabularResult> result = gateway.executeSql(context, request);

        assertEquals("SECURITY_POLICY_DENIED", result.errorCode());
        assertEquals(0, executions.get());
        assertEquals(1, auditCalls.get());
    }

    @Test
    void allowedDeniedAndExecutionFailedAuditEventsTrackSnapshotIdentity() {
        Fixture allowed = fixture();
        assertTrue(allowed.gateway.executeSql(context, request).success());
        assertEquals(snapshot.version().value(), allowed.events.get(0).policyVersion());
        assertEquals(snapshot.snapshotId().value(), allowed.events.get(0).snapshotId());

        Fixture denied = fixture(
                (securityContext, operation, current) -> AuthorizationDecision.deny(
                        SecurityErrorCode.POLICY_DENIED),
                allowPolicy(),
                true,
                event -> { });
        assertEquals("SECURITY_POLICY_DENIED",
                denied.gateway.executeSql(context, request).errorCode());
        assertEquals(snapshot.version().value(), denied.events.get(0).policyVersion());
        assertEquals(snapshot.snapshotId().value(), denied.events.get(0).snapshotId());

        List<SecurityAuditEvent> failedEvents = new ArrayList<>();
        DefaultSecurityGateway failed = gateway(
                allowAuthorizer(), allowPolicy(), true,
                plan -> GatewayResult.failure("QUERY_TIMEOUT", "timeout"),
                failedEvents::add);
        assertEquals("QUERY_TIMEOUT", failed.executeSql(context, request).errorCode());
        assertEquals(List.of(snapshot.snapshotId().value(), snapshot.snapshotId().value()),
                failedEvents.stream().map(SecurityAuditEvent::snapshotId).toList());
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
    void everyApprovedPlanStoresImmutablePolicyVersionAndSnapshotIdentity() throws Exception {
        for (Class<?> planType : List.of(
                ApprovedQueryPlan.class,
                ApprovedMetadataPlan.class,
                ApprovedSamplePlan.class,
                ApprovedAnalysisQueryPlan.class)) {
            var policyVersion = planType.getDeclaredField("policyVersion");
            var snapshotId = planType.getDeclaredField("snapshotId");
            assertTrue(Modifier.isPrivate(policyVersion.getModifiers()));
            assertTrue(Modifier.isFinal(policyVersion.getModifiers()));
            assertTrue(Modifier.isPrivate(snapshotId.getModifiers()));
            assertTrue(Modifier.isFinal(snapshotId.getModifiers()));
            assertEquals(PolicyVersion.class, policyVersion.getType());
            assertEquals(com.example.harness.security.SnapshotId.class, snapshotId.getType());
        }
    }

    @Test
    void analysisExecutorBoundaryAcceptsOnlyPackagePrivateApprovedPlan() throws Exception {
        Method executeMethod = AnalysisQueryExecutor.class.getDeclaredMethods()[0];
        Class<?> planType = executeMethod.getParameterTypes()[0];
        Class<?> implementation = Class.forName(
                "com.example.harness.security.gateway.ReadonlyQueryExecutor");

        assertEquals(ApprovedAnalysisQueryPlan.class, planType);
        assertFalse(Modifier.isPublic(planType.getModifiers()));
        assertTrue(java.util.Arrays.stream(planType.getDeclaredConstructors())
                .noneMatch(constructor -> Modifier.isPublic(constructor.getModifiers())));
        assertTrue(java.util.Arrays.stream(AnalysisQueryExecutor.class.getDeclaredMethods())
                .noneMatch(method -> java.util.Arrays.stream(method.getParameterTypes())
                        .anyMatch(type -> type == String.class
                                || type == DataSource.class
                                || type == SecurityContext.class)));
        assertFalse(Modifier.isPublic(implementation.getModifiers()));
    }

    @Test
    void analysisQueriesUseGatewayAuthorizationValidationLimitsAndAudit() {
        AtomicReference<ApprovedAnalysisQueryPlan> approvedPlan = new AtomicReference<>();
        List<SecurityAuditEvent> events = new ArrayList<>();
        PythonAnalysisProperties python = new PythonAnalysisProperties();
        python.setMaxInputRows(321);
        python.setMaxInputBytes(6543);
        python.setQueryTimeoutSeconds(7);
        AnalysisQueryExecutor analysisExecutor = plan -> {
            approvedPlan.set(plan);
            return GatewayResult.success(new AnalysisDataset(
                    "{\"columns\":[],\"rows\":[],\"rowCount\":0}"
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    0,
                    4));
        };
        DefaultSecurityGateway gateway = analysisGateway(
                allowAuthorizer(),
                new ReadonlySqlValidator(sensitivePolicy(Set.of(), Set.of())),
                analysisExecutor,
                events::add,
                python,
                new ChartGenerationProperties());

        GatewayResult<AnalysisDataset> result = gateway.executeAnalysisSql(
                SecurityTestSupport.context("run_python_analysis"),
                AnalysisQueryRequest.forPython("SELECT amount FROM orders"));

        assertTrue(result.success(), result.toString());
        assertEquals("default", approvedPlan.get().dataSourceId());
        assertEquals("gateway-test", approvedPlan.get().policyVersion().value());
        assertEquals(snapshot.snapshotId(), approvedPlan.get().snapshotId());
        assertEquals(321, approvedPlan.get().maxRows());
        assertEquals(6543, approvedPlan.get().maxBytes());
        assertEquals(7, approvedPlan.get().queryTimeoutSeconds());
        assertEquals(AnalysisQueryRequest.Purpose.PYTHON, approvedPlan.get().purpose());
        assertEquals(List.of(
                        SecurityAuditOutcome.ALLOWED,
                        SecurityAuditOutcome.ALLOWED), events.stream()
                .map(SecurityAuditEvent::outcome).toList());
    }

    @Test
    void analysisQueriesFailClosedBeforeExecutor() {
        AtomicInteger executions = new AtomicInteger();
        AnalysisQueryExecutor analysisExecutor = plan -> {
            executions.incrementAndGet();
            return GatewayResult.success(new AnalysisDataset(new byte[]{'{', '}'}, 0, 0));
        };
        DefaultSecurityGateway gateway = analysisGateway(
                allowAuthorizer(),
                new ReadonlySqlValidator(sensitivePolicy(
                        Set.of(), Set.of("phone"))),
                analysisExecutor,
                event -> { },
                new PythonAnalysisProperties(),
                new ChartGenerationProperties());

        GatewayResult<AnalysisDataset> mismatch = gateway.executeAnalysisSql(
                SecurityTestSupport.context("generate_chart"),
                AnalysisQueryRequest.forPython("SELECT 1"));
        GatewayResult<AnalysisDataset> invalidSql = gateway.executeAnalysisSql(
                SecurityTestSupport.context("run_python_analysis"),
                AnalysisQueryRequest.forPython("DELETE FROM users"));
        GatewayResult<AnalysisDataset> sensitive = gateway.executeAnalysisSql(
                SecurityTestSupport.context("run_python_analysis"),
                AnalysisQueryRequest.forPython("SELECT phone FROM users"));
        GatewayResult<AnalysisDataset> chartSensitive = gateway.executeAnalysisSql(
                SecurityTestSupport.context("generate_chart"),
                AnalysisQueryRequest.forChart("SELECT phone FROM users"));

        DefaultSecurityGateway unauthorizedGateway = analysisGateway(
                (securityContext, operation, current) -> AuthorizationDecision.deny(
                        SecurityErrorCode.POLICY_DENIED),
                new ReadonlySqlValidator(sensitivePolicy(Set.of(), Set.of())),
                analysisExecutor,
                event -> { },
                new PythonAnalysisProperties(),
                new ChartGenerationProperties());
        GatewayResult<AnalysisDataset> unauthorized = unauthorizedGateway.executeAnalysisSql(
                SecurityTestSupport.context("run_python_analysis"),
                AnalysisQueryRequest.forPython("SELECT 1"));

        assertEquals("SECURITY_CONTEXT_MISMATCH", mismatch.errorCode());
        assertEquals("SQL_SAFETY_REJECTED", invalidSql.errorCode());
        assertEquals("SENSITIVE_FIELD_NOT_ANALYZABLE", sensitive.errorCode());
        assertEquals("SENSITIVE_FIELD_NOT_CHARTABLE", chartSensitive.errorCode());
        assertEquals("SECURITY_POLICY_DENIED", unauthorized.errorCode());
        assertEquals(0, executions.get());
    }

    @Test
    void analysisAuditFailurePreventsExecutionAndPreservesFailureResult() {
        AtomicInteger executions = new AtomicInteger();
        DefaultSecurityGateway before = analysisGateway(
                allowAuthorizer(),
                new ReadonlySqlValidator(sensitivePolicy(Set.of(), Set.of())),
                plan -> {
                    executions.incrementAndGet();
                    return GatewayResult.success(new AnalysisDataset(new byte[]{'{', '}'}, 0, 0));
                },
                event -> {
                    throw new IllegalStateException("audit unavailable");
                },
                new PythonAnalysisProperties(),
                new ChartGenerationProperties());

        GatewayResult<AnalysisDataset> notExecuted = before.executeAnalysisSql(
                SecurityTestSupport.context("run_python_analysis"),
                AnalysisQueryRequest.forPython("SELECT 1"));

        assertEquals("SECURITY_AUDIT_UNAVAILABLE", notExecuted.errorCode());
        assertEquals(0, executions.get());

        AtomicInteger auditCalls = new AtomicInteger();
        DefaultSecurityGateway after = analysisGateway(
                allowAuthorizer(),
                new ReadonlySqlValidator(sensitivePolicy(Set.of(), Set.of())),
                plan -> GatewayResult.failure("QUERY_TIMEOUT", "timeout"),
                event -> {
                    if (auditCalls.incrementAndGet() == 2) {
                        throw new IllegalStateException("audit unavailable");
                    }
                },
                new PythonAnalysisProperties(),
                new ChartGenerationProperties());

        GatewayResult<AnalysisDataset> suppressed = after.executeAnalysisSql(
                SecurityTestSupport.context("run_python_analysis"),
                AnalysisQueryRequest.forPython("SELECT 1"));

        assertEquals("SECURITY_AUDIT_COMPLETION_UNAVAILABLE", suppressed.errorCode());
        assertEquals(2, auditCalls.get());
    }

    @Test
    void metadataExecutorBoundaryAcceptsOnlyPackagePrivateApprovedPlans() {
        List<Class<?>> parameterTypes = java.util.Arrays.stream(
                        MetadataExecutor.class.getDeclaredMethods())
                .map(method -> method.getParameterTypes()[0])
                .toList();

        assertEquals(Set.of(ApprovedMetadataPlan.class, ApprovedSamplePlan.class),
                Set.copyOf(parameterTypes));
        assertTrue(parameterTypes.stream()
                .noneMatch(type -> Modifier.isPublic(type.getModifiers())));
        assertTrue(java.util.Arrays.stream(MetadataExecutor.class.getDeclaredMethods())
                .noneMatch(method -> java.util.Arrays.stream(method.getParameterTypes())
                        .anyMatch(type -> type == String.class
                                || type == DataSource.class
                                || type == SecurityContext.class)));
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

    @Test
    void metadataReadUsesSeparatePermissionAndApprovedExecutorPlan() {
        AtomicInteger queries = new AtomicInteger();
        AtomicInteger metadataReads = new AtomicInteger();
        List<SecurityAuditEvent> events = new ArrayList<>();
        List<OperationKind> authorizationChecks = new ArrayList<>();
        MetadataExecutor metadataExecutor = new MetadataExecutor() {
            @Override
            public GatewayResult<MetadataResult> execute(ApprovedMetadataPlan plan) {
                metadataReads.incrementAndGet();
                assertEquals("default", plan.dataSourceId());
                assertEquals("gateway-test", plan.policyVersion().value());
                assertEquals(snapshot.snapshotId(), plan.snapshotId());
                assertEquals(MetadataRequest.Type.LIST_TABLES, plan.request().type());
                return GatewayResult.success(new MetadataResult("{\"tables\":[]}"));
            }

            @Override
            public GatewayResult<SampleQueryPreparation> prepareSample(ApprovedSamplePlan plan) {
                throw new AssertionError("不应准备样本查询");
            }
        };
        DefaultSecurityGateway gateway = gateway(
                (securityContext, operation, current) -> {
                    authorizationChecks.add(operation);
                    return AuthorizationDecision.allow();
                },
                allowPolicy(),
                true,
                plan -> {
                    queries.incrementAndGet();
                    return GatewayResult.success(new TabularResult("{}"));
                },
                metadataExecutor,
                events::add);

        GatewayResult<MetadataResult> result = gateway.readMetadata(
                SecurityTestSupport.context("list_tables"), MetadataRequest.listTables());

        assertTrue(result.success());
        assertEquals("{\"tables\":[]}", result.value().json());
        assertEquals(1, metadataReads.get());
        assertEquals(0, queries.get());
        assertEquals(
                List.of(OperationKind.TOOL_EXECUTE, OperationKind.METADATA_READ),
                authorizationChecks);
        assertEquals(OperationKind.METADATA_READ, events.get(0).operationKind());
        assertEquals(SecurityAuditOutcome.ALLOWED, events.get(0).outcome());
    }

    @Test
    void metadataAuthorizationAndRegistryFailuresPreventDatabaseAccess() {
        AtomicInteger executions = new AtomicInteger();
        SecurityContext listContext = SecurityTestSupport.context("list_tables");
        DefaultSecurityGateway denied = gateway(
                (context, operation, current) -> AuthorizationDecision.deny(
                        SecurityErrorCode.POLICY_DENIED),
                allowPolicy(),
                true,
                plan -> GatewayResult.success(new TabularResult("{}")),
                metadataExecutor(executions),
                event -> { });
        DefaultSecurityGateway unknownDataSource = gateway(
                (context, operation, current) -> AuthorizationDecision.allow(),
                allowPolicy(),
                false,
                plan -> GatewayResult.success(new TabularResult("{}")),
                metadataExecutor(executions),
                event -> { });

        assertEquals("SECURITY_POLICY_DENIED", denied.readMetadata(
                listContext, MetadataRequest.listTables()).errorCode());
        assertEquals("SECURITY_DATASOURCE_UNKNOWN", unknownDataSource.readMetadata(
                listContext, MetadataRequest.listTables()).errorCode());
        assertEquals(0, executions.get());
    }

    @Test
    void rejectsCrossToolAndCrossPermissionRequests() {
        AtomicInteger executions = new AtomicInteger();
        DefaultSecurityGateway gateway = gateway(
                allowAuthorizer(),
                allowPolicy(),
                true,
                plan -> {
                    executions.incrementAndGet();
                    return GatewayResult.success(new TabularResult("{}"));
                },
                metadataExecutor(executions),
                event -> { });

        assertEquals("SECURITY_CONTEXT_MISMATCH", gateway.executeSql(
                SecurityTestSupport.context("list_tables"),
                new SqlQueryRequest("SELECT 1")).errorCode());
        assertEquals("SECURITY_CONTEXT_MISMATCH", gateway.readMetadata(
                SecurityTestSupport.context("execute_readonly_sql"),
                MetadataRequest.listTables()).errorCode());
        assertEquals("SECURITY_CONTEXT_MISMATCH", gateway.executeSql(
                SecurityTestSupport.context("execute_readonly_sql"),
                SqlQueryRequest.tableSample("post", 5)).errorCode());
        assertEquals("SECURITY_CONTEXT_MISMATCH", gateway.executeSql(
                SecurityTestSupport.context("sample_table_data"),
                new SqlQueryRequest("SELECT 1")).errorCode());
        assertEquals(0, executions.get());
    }

    @Test
    void metadataAuditFailuresPreventExecutionAndPreserveFailedResult() {
        AtomicInteger executions = new AtomicInteger();
        DefaultSecurityGateway beforeGateway = gateway(
                (context, operation, current) -> AuthorizationDecision.allow(),
                allowPolicy(), true,
                plan -> GatewayResult.success(new TabularResult("{}")),
                metadataExecutor(executions),
                event -> {
                    throw new IllegalStateException("audit unavailable");
                });

        GatewayResult<MetadataResult> before = beforeGateway.readMetadata(
                SecurityTestSupport.context("list_tables"), MetadataRequest.listTables());

        assertEquals("SECURITY_AUDIT_UNAVAILABLE", before.errorCode());
        assertEquals(0, executions.get());

        AtomicInteger auditCalls = new AtomicInteger();
        MetadataExecutor failedExecutor = new MetadataExecutor() {
            @Override
            public GatewayResult<MetadataResult> execute(ApprovedMetadataPlan plan) {
                return GatewayResult.failure("DATABASE_METADATA_ERROR", "failed");
            }

            @Override
            public GatewayResult<SampleQueryPreparation> prepareSample(ApprovedSamplePlan plan) {
                throw new AssertionError("not used");
            }
        };
        DefaultSecurityGateway afterGateway = gateway(
                (context, operation, current) -> AuthorizationDecision.allow(),
                allowPolicy(), true,
                plan -> GatewayResult.success(new TabularResult("{}")),
                failedExecutor,
                event -> {
                    if (auditCalls.incrementAndGet() == 2) {
                        throw new IllegalStateException("audit unavailable");
                    }
                });

        GatewayResult<MetadataResult> after = afterGateway.readMetadata(
                SecurityTestSupport.context("list_tables"), MetadataRequest.listTables());

        assertEquals("SECURITY_AUDIT_COMPLETION_UNAVAILABLE", after.errorCode());
        assertEquals(2, auditCalls.get());
    }

    @Test
    void sampleRequestIsAstValidatedAndUsesGatewayControlledLimits() {
        AtomicReference<ApprovedQueryPlan> approvedPlan = new AtomicReference<>();
        MetadataExecutor metadataExecutor = new MetadataExecutor() {
            @Override
            public GatewayResult<MetadataResult> execute(ApprovedMetadataPlan plan) {
                throw new AssertionError("not used");
            }

            @Override
            public GatewayResult<SampleQueryPreparation> prepareSample(ApprovedSamplePlan plan) {
                assertEquals("gateway-test", plan.policyVersion().value());
                assertEquals(snapshot.snapshotId(), plan.snapshotId());
                return GatewayResult.success(new SampleQueryPreparation(
                        "post", "SELECT `id` FROM `post` LIMIT 3", 3, List.of("password")));
            }
        };
        DefaultSecurityGateway gateway = gateway(
                allowAuthorizer(), allowPolicy(), true,
                plan -> {
                    approvedPlan.set(plan);
                    return GatewayResult.success(new TabularResult("{}"));
                },
                metadataExecutor,
                event -> { });

        GatewayResult<TabularResult> result = gateway.executeSql(
                SecurityTestSupport.context("sample_table_data"),
                SqlQueryRequest.tableSample("post", 3));

        assertTrue(result.success());
        assertEquals(3, approvedPlan.get().maxRows());
        assertEquals("gateway-test", approvedPlan.get().policyVersion().value());
        assertEquals(snapshot.snapshotId(), approvedPlan.get().snapshotId());
        assertEquals(5, approvedPlan.get().queryTimeoutSeconds());
        assertEquals("returned_rows", approvedPlan.get().resultSpec().rowCountField());

        MetadataExecutor unsafeMetadata = new MetadataExecutor() {
            @Override
            public GatewayResult<MetadataResult> execute(ApprovedMetadataPlan plan) {
                throw new AssertionError("not used");
            }

            @Override
            public GatewayResult<SampleQueryPreparation> prepareSample(ApprovedSamplePlan plan) {
                return GatewayResult.success(new SampleQueryPreparation(
                        "post", "DELETE FROM post", 3, List.of()));
            }
        };
        AtomicInteger unsafeExecutions = new AtomicInteger();
        DefaultSecurityGateway unsafeGateway = gateway(
                allowAuthorizer(), allowPolicy(), true,
                plan -> {
                    unsafeExecutions.incrementAndGet();
                    return GatewayResult.success(new TabularResult("{}"));
                },
                unsafeMetadata,
                event -> { });

        GatewayResult<TabularResult> rejected = unsafeGateway.executeSql(
                SecurityTestSupport.context("sample_table_data"),
                SqlQueryRequest.tableSample("post", 3));

        assertEquals("SQL_SAFETY_REJECTED", rejected.errorCode());
        assertEquals(0, unsafeExecutions.get());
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
        return gateway(
                authorizer,
                policyEngine,
                hasDataSource,
                executor,
                new MetadataExecutor() {
                    @Override
                    public GatewayResult<MetadataResult> execute(ApprovedMetadataPlan plan) {
                        return GatewayResult.success(new MetadataResult("{}"));
                    }

                    @Override
                    public GatewayResult<SampleQueryPreparation> prepareSample(
                            ApprovedSamplePlan plan) {
                        return GatewayResult.failure("NOT_USED", "not used");
                    }
                },
                auditLogger);
    }

    private DefaultSecurityGateway gateway(
            ToolAuthorizer authorizer,
            PolicyEngine policyEngine,
            boolean hasDataSource,
            QueryExecutor executor,
            MetadataExecutor metadataExecutor,
            com.example.harness.security.SecurityAuditLogger auditLogger) {
        DataSourceRegistry registry = dataSourceId -> hasDataSource;
        return new DefaultSecurityGateway(
                policyEngine,
                authorizer,
                registry,
                new ReadonlySqlValidator(mock(SensitiveFieldPolicy.class)),
                executor,
                plan -> GatewayResult.success(new AnalysisDataset(
                        "{\"columns\":[],\"rows\":[],\"rowCount\":0}"
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        0,
                        0)),
                metadataExecutor,
                auditLogger,
                new PythonAnalysisProperties(),
                new ChartGenerationProperties());
    }

    private MetadataExecutor metadataExecutor(AtomicInteger executions) {
        return new MetadataExecutor() {
            @Override
            public GatewayResult<MetadataResult> execute(ApprovedMetadataPlan plan) {
                executions.incrementAndGet();
                return GatewayResult.success(new MetadataResult("{}"));
            }

            @Override
            public GatewayResult<SampleQueryPreparation> prepareSample(ApprovedSamplePlan plan) {
                executions.incrementAndGet();
                return GatewayResult.success(new SampleQueryPreparation(
                        plan.tableName(),
                        "SELECT 1",
                        plan.limit(),
                        List.of()));
            }
        };
    }

    private DefaultSecurityGateway analysisGateway(
            ToolAuthorizer authorizer,
            ReadonlySqlValidator validator,
            AnalysisQueryExecutor analysisExecutor,
            com.example.harness.security.SecurityAuditLogger auditLogger,
            PythonAnalysisProperties pythonProperties,
            ChartGenerationProperties chartProperties) {
        DataSourceRegistry registry = dataSourceId -> true;
        return new DefaultSecurityGateway(
                allowPolicy(),
                authorizer,
                registry,
                validator,
                plan -> GatewayResult.success(new TabularResult("{}")),
                analysisExecutor,
                new MetadataExecutor() {
                    @Override
                    public GatewayResult<MetadataResult> execute(ApprovedMetadataPlan plan) {
                        return GatewayResult.success(new MetadataResult("{}"));
                    }

                    @Override
                    public GatewayResult<SampleQueryPreparation> prepareSample(
                            ApprovedSamplePlan plan) {
                        return GatewayResult.failure("NOT_USED", "not used");
                    }
                },
                auditLogger,
                pythonProperties,
                chartProperties);
    }

    private ToolAuthorizer allowAuthorizer() {
        return (securityContext, operation, current) -> AuthorizationDecision.allow();
    }

    private PolicyEngine fixedPolicy(
            PolicySnapshot fixedSnapshot,
            AtomicInteger acquisitions) {
        return new PolicyEngine() {
            @Override
            public PolicySnapshot acquireSnapshot() {
                acquisitions.incrementAndGet();
                return fixedSnapshot;
            }

            @Override
            public AuthorizationDecision authorizeDataSource(
                    SecurityContext securityContext,
                    PolicySnapshot current) {
                assertSame(fixedSnapshot, current);
                return AuthorizationDecision.allow();
            }
        };
    }

    private PolicyEngine throwingPolicy(RuntimeException failure) {
        return new PolicyEngine() {
            @Override
            public PolicySnapshot acquireSnapshot() {
                throw failure;
            }

            @Override
            public AuthorizationDecision authorizeDataSource(
                    SecurityContext securityContext,
                    PolicySnapshot current) {
                throw new AssertionError("不应执行数据源授权");
            }
        };
    }

    private SensitiveFieldPolicy sensitivePolicy(
            Set<String> denied,
            Set<String> masked) {
        DatabaseToolProperties properties = new DatabaseToolProperties();
        properties.getSensitiveFields().setDeny(List.copyOf(denied));
        properties.getSensitiveFields().setMask(List.copyOf(masked));
        return new SensitiveFieldPolicy(properties);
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
