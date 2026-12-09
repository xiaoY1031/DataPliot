package com.example.harness.security;

import com.example.harness.tool.ToolExecutor;
import com.example.harness.tool.ToolRegistry;
import com.example.harness.tool.ToolResult;
import com.example.harness.trace.ToolTraceRecorder;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** 测试专用安全夹具，确保工具测试也经过正式授权入口。 */
public final class SecurityTestSupport {

    private static final String PRINCIPAL_ID = "development-local";
    private static final String DATA_SOURCE_ID = "default";

    private SecurityTestSupport() {
    }

    public static Principal principal() {
        return principal(PRINCIPAL_ID);
    }

    public static Principal principal(String principalId) {
        return new DevelopmentPrincipalResolver(principalId).resolvePrincipal();
    }

    public static SecurityContext context(String toolName) {
        return new SecurityContext(
                principal(), toolName, DATA_SOURCE_ID, "test-task", UUID.randomUUID().toString());
    }

    public static ToolExecutor executor(ToolRegistry registry, ObjectMapper objectMapper) {
        return executor(registry, objectMapper, null, event -> { });
    }

    public static ToolExecutor executor(
            ToolRegistry registry,
            ObjectMapper objectMapper,
            ToolTraceRecorder traceRecorder) {
        return executor(registry, objectMapper, traceRecorder, event -> { });
    }

    public static ToolExecutor executor(
            ToolRegistry registry,
            ObjectMapper objectMapper,
            ToolTraceRecorder traceRecorder,
            SecurityAuditLogger auditLogger) {
        PolicySnapshot snapshot = snapshot(registry);
        PolicyEngine policyEngine = new PolicyEngine() {
            @Override
            public PolicySnapshot acquireSnapshot() {
                return snapshot;
            }

            @Override
            public AuthorizationDecision authorizeDataSource(
                    SecurityContext securityContext,
                    PolicySnapshot policySnapshot) {
                return policySnapshot.dataSourceAccess(securityContext.dataSourceId()) == PolicyAccess.ALLOW
                        ? AuthorizationDecision.allow()
                        : AuthorizationDecision.deny(SecurityErrorCode.POLICY_DENIED);
            }
        };
        return new ToolExecutor(
                registry,
                objectMapper,
                traceRecorder,
                policyEngine,
                new ExactToolAuthorizer(),
                auditLogger);
    }

    public static ToolResult execute(
            ToolExecutor executor,
            String toolCallId,
            String toolName,
            String rawArguments) {
        return executor.execute(context(toolName), toolCallId, toolName, rawArguments);
    }

    public static PolicySnapshot snapshot(String... toolNames) {
        Set<String> tools = Set.of(toolNames);
        return new PolicySnapshot(
                new PolicyVersion("test"),
                Set.of(PRINCIPAL_ID),
                tools,
                Map.of(DATA_SOURCE_ID, PolicyAccess.ALLOW),
                Set.of(),
                Instant.now());
    }

    public static PolicySnapshot snapshot(
            String version,
            String toolName,
            Set<OperationKind> operations) {
        Set<PolicySnapshot.AuthorizationGrant> grants = operations.stream()
                .map(operation -> new PolicySnapshot.AuthorizationGrant(
                        PRINCIPAL_ID, toolName, DATA_SOURCE_ID, operation))
                .collect(Collectors.toUnmodifiableSet());
        return new PolicySnapshot(
                new PolicyVersion(version),
                Set.of(PRINCIPAL_ID),
                Set.of(toolName),
                Map.of(DATA_SOURCE_ID, PolicyAccess.ALLOW),
                grants,
                Instant.now());
    }

    public static PolicySnapshot snapshot(
            String version,
            Map<String, Set<OperationKind>> operationsByTool) {
        Set<String> tools = Set.copyOf(operationsByTool.keySet());
        Set<PolicySnapshot.AuthorizationGrant> grants = operationsByTool.entrySet().stream()
                .flatMap(entry -> entry.getValue().stream()
                        .map(operation -> new PolicySnapshot.AuthorizationGrant(
                                PRINCIPAL_ID,
                                entry.getKey(),
                                DATA_SOURCE_ID,
                                operation)))
                .collect(Collectors.toUnmodifiableSet());
        return new PolicySnapshot(
                new PolicyVersion(version),
                Set.of(PRINCIPAL_ID),
                tools,
                Map.of(DATA_SOURCE_ID, PolicyAccess.ALLOW),
                grants,
                Instant.now());
    }

    private static PolicySnapshot snapshot(ToolRegistry registry) {
        Set<String> tools = registry.listDefinitions().stream()
                .map(definition -> definition.name())
                .collect(Collectors.toUnmodifiableSet());
        Set<PolicySnapshot.AuthorizationGrant> grants = tools.stream()
                .map(tool -> new PolicySnapshot.AuthorizationGrant(
                        PRINCIPAL_ID, tool, DATA_SOURCE_ID, OperationKind.TOOL_EXECUTE))
                .collect(Collectors.toUnmodifiableSet());
        return new PolicySnapshot(
                new PolicyVersion("test"),
                Set.of(PRINCIPAL_ID),
                tools,
                Map.of(DATA_SOURCE_ID, PolicyAccess.ALLOW),
                grants,
                Instant.now());
    }
}
