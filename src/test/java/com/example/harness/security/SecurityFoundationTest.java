package com.example.harness.security;

import com.example.harness.tool.AgentTool;
import com.example.harness.tool.ToolDefinition;
import com.example.harness.tool.ToolExecutor;
import com.example.harness.tool.ToolInvocation;
import com.example.harness.tool.ToolRegistry;
import com.example.harness.tool.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecurityFoundationTest {

    @TempDir
    Path temporaryDirectory;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void missingIdentityAndContextAreDeniedBeforeToolExecution() {
        AtomicInteger executions = new AtomicInteger();
        ToolExecutor executor = executor(executions, policy("1", "ALLOW", true), new ArrayList<>());

        ToolResult missingContext = executor.execute("call-1", "fake_tool", "{}");
        ToolResult missingPrincipal = executor.execute((SecurityContext) null,
                "call-2", "fake_tool", "{}");

        assertEquals("SECURITY_CONTEXT_REQUIRED", missingContext.errorCode());
        assertEquals("SECURITY_CONTEXT_REQUIRED", missingPrincipal.errorCode());
        assertEquals(0, executions.get());
    }

    @Test
    void unknownPrincipalToolDataSourceAndOperationAreDeniedExactly() {
        YamlPolicyEngine engine = engine(policy("1", "ALLOW", true));
        PolicySnapshot snapshot = engine.acquireSnapshot();
        ExactToolAuthorizer authorizer = new ExactToolAuthorizer();

        assertEquals(SecurityErrorCode.PRINCIPAL_UNKNOWN,
                authorizer.authorize(context("unknown", "fake_tool", "default"),
                        OperationKind.TOOL_EXECUTE, snapshot).denialReason());
        assertEquals(SecurityErrorCode.TOOL_UNKNOWN,
                authorizer.authorize(context("allowed", "missing_tool", "default"),
                        OperationKind.TOOL_EXECUTE, snapshot).denialReason());
        assertEquals(SecurityErrorCode.DATASOURCE_UNKNOWN,
                authorizer.authorize(context("allowed", "fake_tool", "missing"),
                        OperationKind.TOOL_EXECUTE, snapshot).denialReason());
        assertEquals(SecurityErrorCode.POLICY_DENIED,
                authorizer.authorize(context("allowed", "fake_tool", "default"),
                        OperationKind.SQL_QUERY, snapshot).denialReason());
    }

    @Test
    void missingAndMalformedPolicyFilesFailClosed() throws IOException {
        YamlPolicyEngine missing = new YamlPolicyEngine(
                new DefaultResourceLoader(),
                temporaryDirectory.resolve("missing.yml").toUri().toString());
        SecurityAccessException missingError = assertThrows(
                SecurityAccessException.class, missing::acquireSnapshot);
        assertEquals(SecurityErrorCode.POLICY_UNAVAILABLE, missingError.error());

        Path malformedFile = temporaryDirectory.resolve("malformed.yml");
        Files.writeString(malformedFile, "version: [broken\n");
        SecurityAccessException malformedError = assertThrows(
                SecurityAccessException.class,
                () -> engine(malformedFile).acquireSnapshot());
        assertEquals(SecurityErrorCode.POLICY_INVALID, malformedError.error());
    }

    @Test
    void duplicateKeysAndUnknownPolicyValuesFailClosed() throws IOException {
        Path duplicate = temporaryDirectory.resolve("duplicate.yml");
        Files.writeString(duplicate, """
                version: "1"
                version: "2"
                principals: [allowed]
                tools: [fake_tool]
                datasources:
                  default: {access: ALLOW}
                authorizations: []
                """);
        assertEquals(SecurityErrorCode.POLICY_INVALID,
                assertThrows(SecurityAccessException.class,
                        () -> engine(duplicate).acquireSnapshot()).error());

        Path invalidAccess = temporaryDirectory.resolve("invalid-access.yml");
        Files.writeString(invalidAccess, policyText("1", "UNKNOWN", true));
        assertEquals(SecurityErrorCode.POLICY_INVALID,
                assertThrows(SecurityAccessException.class,
                        () -> engine(invalidAccess).acquireSnapshot()).error());
    }

    @Test
    void emptyDatabaseHierarchyRemainsSupported() {
        PolicySnapshot snapshot = engine(policy("empty-databases", "ALLOW", true))
                .acquireSnapshot();

        assertEquals("empty-databases", snapshot.version().value());
        assertEquals(PolicyAccess.ALLOW, snapshot.dataSourceAccess("default"));
    }

    @Test
    void nonEmptyDatabaseTableAndColumnPoliciesAreRejectedAsUnsupported() throws IOException {
        Path databasePolicy = writePolicy("database-policy.yml", """
                version: "database-policy"
                principals: [allowed]
                tools: [fake_tool]
                datasources:
                  default:
                    access: ALLOW
                    databases:
                      campus:
                        access: ALLOW
                authorizations: []
                """);
        Path tablePolicy = writePolicy("table-policy.yml", """
                version: "table-policy"
                principals: [allowed]
                tools: [fake_tool]
                datasources:
                  default:
                    access: ALLOW
                    databases:
                      campus:
                        access: ALLOW
                        tables:
                          users:
                            access: DENY
                authorizations: []
                """);
        Path columnPolicy = writePolicy("column-policy.yml", """
                version: "column-policy"
                principals: [allowed]
                tools: [fake_tool]
                datasources:
                  default:
                    access: ALLOW
                    databases:
                      campus:
                        access: ALLOW
                        tables:
                          users:
                            access: ALLOW
                            columns:
                              phone:
                                access: DENY
                authorizations: []
                """);

        assertUnsupported(databasePolicy);
        assertUnsupported(tablePolicy);
        assertUnsupported(columnPolicy);
    }

    @Test
    void unknownNestedPolicyFieldRemainsInvalid() throws IOException {
        Path unknown = writePolicy("unknown-nested.yml", """
                version: "unknown-nested"
                principals: [allowed]
                tools: [fake_tool]
                datasources:
                  default:
                    access: ALLOW
                    databases:
                      campus:
                        access: ALLOW
                        future_policy: enabled
                authorizations: []
                """);

        SecurityAccessException error = assertThrows(
                SecurityAccessException.class,
                () -> engine(unknown).acquireSnapshot());

        assertEquals(SecurityErrorCode.POLICY_INVALID, error.error());
    }

    @Test
    void invalidHotUpdateCannotReplaceLastValidSnapshot() throws IOException {
        Path file = policy("stable-version", "ALLOW", true);
        List<PolicyLoadAuditEvent> policyEvents = new ArrayList<>();
        YamlPolicyEngine engine = engine(file, policyAuditLogger(policyEvents));
        PolicySnapshot stable = engine.acquireSnapshot();

        Files.writeString(file, """
                version: "unsupported-version"
                principals: [allowed]
                tools: [fake_tool]
                datasources:
                  default:
                    access: DENY
                    databases:
                      campus:
                        access: ALLOW
                authorizations: []
                """);
        PolicySnapshot retained = engine.acquireSnapshot();

        assertSame(stable, retained);
        assertEquals("stable-version", retained.version().value());
        assertEquals(PolicyAccess.ALLOW, retained.dataSourceAccess("default"));
        assertTrue(retained.allows(
                "allowed", "fake_tool", "default", OperationKind.TOOL_EXECUTE));
        assertEquals(1, policyEvents.size());
        assertEquals("stable-version", policyEvents.get(0).retainedPolicyVersion());
        assertEquals("POLICY_FEATURE_UNSUPPORTED", policyEvents.get(0).errorCode());

        Files.writeString(file, policyText("new-valid-version", "DENY", false));
        PolicySnapshot updated = engine.acquireSnapshot();
        assertEquals("new-valid-version", updated.version().value());
        assertEquals(PolicyAccess.DENY, updated.dataSourceAccess("default"));
    }

    @Test
    void policyProviderUnavailabilityDoesNotFallBackToAStaleSnapshot() throws IOException {
        Path file = policy("provider-stable", "ALLOW", true);
        List<PolicyLoadAuditEvent> policyEvents = new ArrayList<>();
        YamlPolicyEngine engine = engine(file, policyAuditLogger(policyEvents));
        PolicySnapshot stable = engine.acquireSnapshot();

        Files.delete(file);
        SecurityAccessException unavailable = assertThrows(
                SecurityAccessException.class,
                engine::acquireSnapshot);

        assertEquals(SecurityErrorCode.POLICY_UNAVAILABLE, unavailable.error());
        assertEquals("provider-stable", stable.version().value());
        assertEquals(1, policyEvents.size());
        assertEquals("provider-stable", policyEvents.get(0).retainedPolicyVersion());
        assertEquals("SECURITY_POLICY_UNAVAILABLE", policyEvents.get(0).errorCode());

        Files.writeString(file, policyText("provider-recovered", "DENY", false));
        PolicySnapshot recovered = engine.acquireSnapshot();
        assertEquals("provider-recovered", recovered.version().value());
        assertEquals(PolicyAccess.DENY, recovered.dataSourceAccess("default"));
    }

    @Test
    void invalidHotUpdateAuditFailurePreventsUseOfTheRetainedSnapshot() throws IOException {
        Path file = policy("audit-stable", "ALLOW", true);
        SecurityAuditLogger unavailableAudit = new SecurityAuditLogger() {
            @Override
            public void record(SecurityAuditEvent event) {
            }

            @Override
            public void recordPolicyLoadFailure(PolicyLoadAuditEvent event) {
                throw new IllegalStateException("audit offline");
            }
        };
        YamlPolicyEngine engine = engine(file, unavailableAudit);
        PolicySnapshot stable = engine.acquireSnapshot();

        Files.writeString(file, policyTextWithOperations(
                "audit-unsupported", "[TOOL_EXECUTE, SAMPLE_READ]"));
        SecurityAccessException error = assertThrows(
                SecurityAccessException.class,
                engine::acquireSnapshot);

        assertEquals(SecurityErrorCode.AUDIT_UNAVAILABLE, error.error());
        assertEquals("audit-stable", stable.version().value());
    }

    @Test
    void initialUnsupportedPolicyFailsClosed() throws IOException {
        Path unsupported = writePolicy("initial-unsupported.yml", """
                version: "unsupported"
                principals: [allowed]
                tools: [fake_tool]
                datasources:
                  default:
                    access: ALLOW
                    databases:
                      campus:
                        access: ALLOW
                authorizations: []
                """);

        assertUnsupported(unsupported);
    }

    @Test
    void acquiredSnapshotDoesNotChangeAfterPolicyHotUpdate() throws IOException {
        Path file = policy("version-one", "ALLOW", true);
        YamlPolicyEngine engine = engine(file);
        PolicySnapshot first = engine.acquireSnapshot();

        Files.writeString(file, policyText("version-two", "DENY", false));
        PolicySnapshot second = engine.acquireSnapshot();

        assertEquals("version-one", first.version().value());
        assertEquals(PolicyAccess.ALLOW, first.dataSourceAccess("default"));
        assertTrue(first.allows("allowed", "fake_tool", "default", OperationKind.TOOL_EXECUTE));
        assertEquals("version-two", second.version().value());
        assertEquals(PolicyAccess.DENY, second.dataSourceAccess("default"));
        assertFalse(second.allows("allowed", "fake_tool", "default", OperationKind.TOOL_EXECUTE));
    }

    @Test
    void productionPolicySeparatelyAuthorizesAnalysisDatabaseReads() {
        PolicySnapshot snapshot = new YamlPolicyEngine(
                new DefaultResourceLoader(),
                "classpath:datapilot-security-policy.yml")
                .acquireSnapshot();

        assertTrue(snapshot.allows(
                "development-local", "run_python_analysis", "default",
                OperationKind.TOOL_EXECUTE));
        assertTrue(snapshot.allows(
                "development-local", "run_python_analysis", "default",
                OperationKind.SQL_QUERY));
        assertTrue(snapshot.allows(
                "development-local", "generate_chart", "default",
                OperationKind.TOOL_EXECUTE));
        assertTrue(snapshot.allows(
                "development-local", "generate_chart", "default",
                OperationKind.SQL_QUERY));
    }

    @Test
    void onlyFullyEnforcedOperationsCanBeConfigured() throws IOException {
        Path file = writePolicy(
                "supported-operations.yml",
                policyTextWithOperations(
                        "supported-operations",
                        "[TOOL_EXECUTE, SQL_QUERY, METADATA_READ]"));

        PolicySnapshot snapshot = engine(file).acquireSnapshot();

        assertTrue(snapshot.allows(
                "allowed", "fake_tool", "default", OperationKind.TOOL_EXECUTE));
        assertTrue(snapshot.allows(
                "allowed", "fake_tool", "default", OperationKind.SQL_QUERY));
        assertTrue(snapshot.allows(
                "allowed", "fake_tool", "default", OperationKind.METADATA_READ));
    }

    @Test
    void knownButUnenforcedOperationsAreRejectedAsUnsupported() throws IOException {
        for (OperationKind operation : List.of(
                OperationKind.SAMPLE_READ,
                OperationKind.PYTHON_ANALYSIS,
                OperationKind.CHART_RENDER)) {
            Path file = writePolicy(
                    "unsupported-" + operation + ".yml",
                    policyTextWithOperations(operation.name(), "[" + operation + "]"));

            assertUnsupported(file);
        }
    }

    @Test
    void unknownOperationRemainsInvalid() throws IOException {
        Path file = writePolicy(
                "unknown-operation.yml",
                policyTextWithOperations("unknown-operation", "[FUTURE_DATABASE_ACCESS]"));

        SecurityAccessException error = assertThrows(
                SecurityAccessException.class,
                () -> engine(file).acquireSnapshot());

        assertEquals(SecurityErrorCode.POLICY_INVALID, error.error());
    }

    @Test
    void mixedSupportedAndUnsupportedOperationsRejectTheWholePolicy() throws IOException {
        Path file = writePolicy(
                "mixed-operations.yml",
                policyTextWithOperations(
                        "mixed-operations",
                        "[TOOL_EXECUTE, SQL_QUERY, SAMPLE_READ]"));
        YamlPolicyEngine engine = engine(file);

        assertEquals(SecurityErrorCode.POLICY_FEATURE_UNSUPPORTED,
                assertThrows(SecurityAccessException.class, engine::acquireSnapshot).error());
        assertEquals(SecurityErrorCode.POLICY_FEATURE_UNSUPPORTED,
                assertThrows(SecurityAccessException.class, engine::acquireSnapshot).error());
    }

    @Test
    void unsupportedOperationHotUpdateCannotReplaceLastValidSnapshot() throws IOException {
        Path file = writePolicy(
                "operation-hot-update.yml",
                policyTextWithOperations("operation-stable", "[TOOL_EXECUTE]"));
        YamlPolicyEngine engine = engine(file);
        PolicySnapshot stable = engine.acquireSnapshot();

        Files.writeString(file, policyTextWithOperations(
                "operation-unsupported", "[TOOL_EXECUTE, CHART_RENDER]"));
        PolicySnapshot retained = engine.acquireSnapshot();

        assertSame(stable, retained);
        assertEquals("operation-stable", retained.version().value());
        assertTrue(retained.allows(
                "allowed", "fake_tool", "default", OperationKind.TOOL_EXECUTE));
        assertFalse(retained.allows(
                "allowed", "fake_tool", "default", OperationKind.CHART_RENDER));
    }

    @Test
    void toolArgumentsCannotReplaceTrustedPrincipal() {
        AtomicInteger executions = new AtomicInteger();
        List<SecurityAuditEvent> events = new ArrayList<>();
        ToolExecutor executor = executor(executions, policy("1", "ALLOW", true), events);
        SecurityContext context = context("allowed", "fake_tool", "default");

        ToolResult result = executor.execute(
                context,
                "call-1",
                "fake_tool",
                "{\"principal\":\"attacker\",\"taskId\":\"another-task\"}");

        assertTrue(result.success());
        assertEquals(1, executions.get());
        assertEquals("allowed", events.get(0).principalId());
        assertEquals("task-1", events.get(0).taskId());
        assertEquals("request-1", events.get(0).requestId());
        assertEquals(SecurityAuditStage.TOOL_ENTRY, events.get(0).stage());
    }

    @Test
    void securityAuditRecordsSuccessfulAndFailedAuthorization() {
        AtomicInteger executions = new AtomicInteger();
        List<SecurityAuditEvent> events = new ArrayList<>();
        ToolExecutor executor = executor(executions, policy("audit-v1", "ALLOW", true), events);

        ToolResult allowed = executor.execute(
                context("allowed", "fake_tool", "default"),
                "call-ok", "fake_tool", "{}");
        ToolResult denied = executor.execute(
                context("unknown", "fake_tool", "default"),
                "call-denied", "fake_tool", "{}");

        assertTrue(allowed.success());
        assertFalse(denied.success());
        assertEquals("SECURITY_PRINCIPAL_UNKNOWN", denied.errorCode());
        assertEquals(3, events.size());
        assertTrue(events.get(0).authorized());
        assertEquals("audit-v1", events.get(0).policyVersion());
        assertTrue(events.get(0).snapshotId().matches("sha256:[0-9a-f]{64}"));
        assertEquals("task-1", events.get(0).taskId());
        assertEquals(SecurityAuditStage.TOOL_ENTRY, events.get(0).stage());
        assertEquals(OperationKind.TOOL_EXECUTE, events.get(0).operationKind());
        assertTrue(events.get(1).authorized());
        assertEquals(events.get(0).snapshotId(), events.get(1).snapshotId());
        assertEquals("task-1", events.get(1).taskId());
        assertEquals(SecurityAuditStage.TOOL_COMPLETION, events.get(1).stage());
        assertEquals(OperationKind.TOOL_EXECUTE, events.get(1).operationKind());
        assertFalse(events.get(2).authorized());
        assertEquals(events.get(0).snapshotId(), events.get(2).snapshotId());
        assertEquals("task-1", events.get(2).taskId());
        assertEquals(SecurityAuditStage.TOOL_ENTRY, events.get(2).stage());
        assertEquals(OperationKind.TOOL_EXECUTE, events.get(2).operationKind());
        assertEquals("SECURITY_PRINCIPAL_UNKNOWN", events.get(2).errorCode());
    }

    @Test
    void toolEntryAuditFailureFailsClosedWithoutReplacingAnExistingDenial() {
        AtomicInteger allowedExecutions = new AtomicInteger();
        ToolExecutor allowed = executor(
                allowedExecutions,
                policy("audit-unavailable", "ALLOW", true),
                event -> {
                    throw new IllegalStateException("audit offline");
                });

        ToolResult unavailable = allowed.execute(
                context("allowed", "fake_tool", "default"),
                "call-audit", "fake_tool", "{}");

        assertEquals("SECURITY_AUDIT_UNAVAILABLE", unavailable.errorCode());
        assertEquals(0, allowedExecutions.get());

        AtomicInteger deniedExecutions = new AtomicInteger();
        ToolExecutor denied = executor(
                deniedExecutions,
                policy("policy-denied", "ALLOW", false),
                event -> {
                    throw new IllegalStateException("audit offline");
                });

        ToolResult originalDenial = denied.execute(
                context("allowed", "fake_tool", "default"),
                "call-denied", "fake_tool", "{}");

        assertEquals("SECURITY_POLICY_DENIED", originalDenial.errorCode());
        assertEquals(0, deniedExecutions.get());
    }

    private ToolExecutor executor(
            AtomicInteger executions,
            Path policyFile,
            List<SecurityAuditEvent> events) {
        return executor(executions, policyFile, events::add);
    }

    private ToolExecutor executor(
            AtomicInteger executions,
            Path policyFile,
            SecurityAuditLogger auditLogger) {
        AgentTool tool = new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return new ToolDefinition(
                        "fake_tool",
                        "security test tool",
                        Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "principal", Map.of("type", "string"),
                                        "taskId", Map.of("type", "string"))));
            }

            @Override
            public ToolResult execute(ToolInvocation invocation) {
                executions.incrementAndGet();
                return ToolResult.success("ok");
            }
        };
        return new ToolExecutor(
                new ToolRegistry(List.of(tool)),
                objectMapper,
                null,
                engine(policyFile),
                new ExactToolAuthorizer(),
                auditLogger);
    }

    private SecurityContext context(String principalId, String tool, String dataSource) {
        return new SecurityContext(
                SecurityTestSupport.principal(principalId),
                tool,
                dataSource,
                "task-1",
                "request-1");
    }

    private YamlPolicyEngine engine(Path file) {
        return new YamlPolicyEngine(new DefaultResourceLoader(), file.toUri().toString());
    }

    private YamlPolicyEngine engine(Path file, SecurityAuditLogger auditLogger) {
        return new YamlPolicyEngine(
                new DefaultResourceLoader(), file.toUri().toString(), auditLogger);
    }

    private SecurityAuditLogger policyAuditLogger(List<PolicyLoadAuditEvent> events) {
        return new SecurityAuditLogger() {
            @Override
            public void record(SecurityAuditEvent event) {
            }

            @Override
            public void recordPolicyLoadFailure(PolicyLoadAuditEvent event) {
                events.add(event);
            }
        };
    }

    private Path policy(String version, String access, boolean grant) {
        try {
            Path file = temporaryDirectory.resolve("policy-" + System.nanoTime() + ".yml");
            Files.writeString(file, policyText(version, access, grant));
            return file;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private Path writePolicy(String fileName, String content) throws IOException {
        Path file = temporaryDirectory.resolve(fileName);
        Files.writeString(file, content);
        return file;
    }

    private void assertUnsupported(Path file) {
        SecurityAccessException error = assertThrows(
                SecurityAccessException.class,
                () -> engine(file).acquireSnapshot());
        assertEquals(SecurityErrorCode.POLICY_FEATURE_UNSUPPORTED, error.error());
        assertEquals("POLICY_FEATURE_UNSUPPORTED", error.error().code());
    }

    private String policyText(String version, String access, boolean grant) {
        String authorizations = grant
                ? """
                  - principal: allowed
                    tool: fake_tool
                    datasource: default
                    operations: [TOOL_EXECUTE]
                """
                : "[]\n";
        return """
                version: "%s"
                principals: [allowed]
                tools: [fake_tool]
                datasources:
                  default:
                    access: %s
                    databases: {}
                authorizations:
                %s""".formatted(version, access, authorizations.indent(2));
    }

    private String policyTextWithOperations(String version, String operations) {
        return """
                version: "%s"
                principals: [allowed]
                tools: [fake_tool]
                datasources:
                  default:
                    access: ALLOW
                    databases: {}
                authorizations:
                  - principal: allowed
                    tool: fake_tool
                    datasource: default
                    operations: %s
                """.formatted(version, operations);
    }
}
