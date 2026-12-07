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
        assertEquals(SecurityErrorCode.OPERATION_NOT_AUTHORIZED,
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
        assertEquals("request-1", events.get(0).requestId());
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
        assertEquals(2, events.size());
        assertTrue(events.get(0).authorized());
        assertEquals("audit-v1", events.get(0).policyVersion());
        assertFalse(events.get(1).authorized());
        assertEquals("SECURITY_PRINCIPAL_UNKNOWN", events.get(1).errorCode());
    }

    private ToolExecutor executor(
            AtomicInteger executions,
            Path policyFile,
            List<SecurityAuditEvent> events) {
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
                events::add);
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

    private Path policy(String version, String access, boolean grant) {
        try {
            Path file = temporaryDirectory.resolve("policy-" + System.nanoTime() + ".yml");
            Files.writeString(file, policyText(version, access, grant));
            return file;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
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
}
