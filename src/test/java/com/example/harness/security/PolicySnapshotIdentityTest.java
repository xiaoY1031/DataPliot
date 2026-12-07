package com.example.harness.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PolicySnapshotIdentityTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void effectiveMapAndSetIterationOrderDoNotChangeSnapshotId() {
        Set<String> principalsA = new LinkedHashSet<>(List.of("bob", "alice"));
        Set<String> principalsB = new LinkedHashSet<>(List.of("alice", "bob"));
        Set<String> toolsA = new LinkedHashSet<>(List.of("metadata", "sql"));
        Set<String> toolsB = new LinkedHashSet<>(List.of("sql", "metadata"));
        Map<String, PolicyAccess> dataSourcesA = new LinkedHashMap<>();
        dataSourcesA.put("zeta", PolicyAccess.DENY);
        dataSourcesA.put("alpha", PolicyAccess.ALLOW);
        Map<String, PolicyAccess> dataSourcesB = new LinkedHashMap<>();
        dataSourcesB.put("alpha", PolicyAccess.ALLOW);
        dataSourcesB.put("zeta", PolicyAccess.DENY);
        Set<PolicySnapshot.AuthorizationGrant> grantsA = new LinkedHashSet<>(List.of(
                grant("bob", "metadata", "zeta", OperationKind.METADATA_READ),
                grant("alice", "sql", "alpha", OperationKind.SQL_QUERY)));
        Set<PolicySnapshot.AuthorizationGrant> grantsB = new LinkedHashSet<>(List.of(
                grant("alice", "sql", "alpha", OperationKind.SQL_QUERY),
                grant("bob", "metadata", "zeta", OperationKind.METADATA_READ)));

        PolicySnapshot first = new PolicySnapshot(
                new PolicyVersion("v1"), principalsA, toolsA,
                dataSourcesA, grantsA, Instant.EPOCH);
        PolicySnapshot second = new PolicySnapshot(
                new PolicyVersion("v2"), principalsB, toolsB,
                dataSourcesB, grantsB, Instant.now());

        assertEquals(first.snapshotId(), second.snapshotId());
        assertNotEquals(first.version(), second.version());
        assertTrue(first.snapshotId().value().matches("sha256:[0-9a-f]{64}"));
    }

    @Test
    void snapshotDefensivelyCopiesIdentityBearingCollections() {
        Set<String> principals = new LinkedHashSet<>(Set.of("allowed"));
        Set<String> tools = new LinkedHashSet<>(Set.of("fake_tool"));
        Map<String, PolicyAccess> dataSources = new LinkedHashMap<>(
                Map.of("default", PolicyAccess.ALLOW));
        Set<PolicySnapshot.AuthorizationGrant> grants = new LinkedHashSet<>(Set.of(
                grant("allowed", "fake_tool", "default", OperationKind.TOOL_EXECUTE)));
        PolicySnapshot snapshot = new PolicySnapshot(
                new PolicyVersion("immutable"), principals, tools,
                dataSources, grants, Instant.now());
        SnapshotId identity = snapshot.snapshotId();

        principals.add("attacker");
        tools.add("other_tool");
        dataSources.put("other", PolicyAccess.ALLOW);
        grants.clear();

        assertEquals(identity, snapshot.snapshotId());
        assertFalse(snapshot.knowsPrincipal("attacker"));
        assertFalse(snapshot.knowsTool("other_tool"));
        assertFalse(snapshot.knowsDataSource("other"));
        assertTrue(snapshot.allows(
                "allowed", "fake_tool", "default", OperationKind.TOOL_EXECUTE));
    }

    @Test
    void yamlFieldListMapAndAuthorizationOrderDoNotChangeSnapshotId() throws IOException {
        Path file = write("ordered.yml", orderedPolicy("v1"));
        YamlPolicyEngine engine = engine(file);
        PolicySnapshot first = engine.acquireSnapshot();

        Files.writeString(file, reorderedPolicy("v1"));
        PolicySnapshot second = engine.acquireSnapshot();

        assertEquals(first.snapshotId(), second.snapshotId());
        assertEquals(first.version(), second.version());
    }

    @Test
    void policyVersionAndLoadTimeDoNotChangeContentIdentity() throws IOException {
        Path file = write("version-change.yml", simplePolicy("v1", "ALLOW", true, true));
        YamlPolicyEngine engine = engine(file);
        PolicySnapshot first = engine.acquireSnapshot();

        Files.writeString(file, simplePolicy("v2", "ALLOW", true, false));
        PolicySnapshot second = engine.acquireSnapshot();

        assertEquals(first.snapshotId(), second.snapshotId());
        assertNotEquals(first.version(), second.version());
    }

    @Test
    void missingAndExplicitEmptyUnsupportedHierarchyHaveSameEffectiveIdentity()
            throws IOException {
        PolicySnapshot missing = engine(write(
                "missing-databases.yml",
                simplePolicy("v1", "ALLOW", true, false))).acquireSnapshot();
        PolicySnapshot explicit = engine(write(
                "empty-databases.yml",
                simplePolicy("v2", "ALLOW", true, true))).acquireSnapshot();

        assertEquals(missing.snapshotId(), explicit.snapshotId());
    }

    @Test
    void nullAndEmptyCollectionsKeepTheirExistingDifferentSemantics() throws IOException {
        PolicySnapshot emptyAuthorizations = engine(write(
                "empty-authorizations.yml",
                simplePolicy("empty", "ALLOW", false, true))).acquireSnapshot();
        Path nullAuthorizations = write("null-authorizations.yml", """
                version: null-auth
                principals: [allowed]
                tools: [fake_tool]
                datasources:
                  default: {access: ALLOW}
                authorizations:
                """);

        SecurityAccessException error = assertThrows(
                SecurityAccessException.class,
                () -> engine(nullAuthorizations).acquireSnapshot());

        assertEquals(SecurityErrorCode.POLICY_INVALID, error.error());
        assertFalse(emptyAuthorizations.allows(
                "allowed", "fake_tool", "default", OperationKind.TOOL_EXECUTE));
    }

    @Test
    void sameVersionDifferentContentIsRejectedWithoutReplacingEffectiveSnapshot()
            throws IOException {
        Path file = write("version-conflict.yml", simplePolicy("v1", "ALLOW", true, true));
        List<PolicyLoadAuditEvent> loadEvents = new ArrayList<>();
        YamlPolicyEngine engine = engine(file, policyAuditLogger(loadEvents));
        PolicySnapshot stable = engine.acquireSnapshot();

        Files.writeString(file, simplePolicy("v1", "DENY", false, true));
        SecurityAccessException conflict = assertThrows(
                SecurityAccessException.class, engine::acquireSnapshot);

        assertEquals(SecurityErrorCode.POLICY_VERSION_CONFLICT, conflict.error());
        assertEquals("POLICY_VERSION_CONFLICT", conflict.error().code());
        assertEquals(1, loadEvents.size());
        assertEquals(stable.version().value(), loadEvents.get(0).retainedPolicyVersion());
        assertEquals(stable.snapshotId().value(), loadEvents.get(0).retainedSnapshotId());

        Files.writeString(file, reorderedSimplePolicy("v1", "ALLOW", true));
        PolicySnapshot restored = engine.acquireSnapshot();
        assertEquals(stable.snapshotId(), restored.snapshotId());
        assertEquals(PolicyAccess.ALLOW, restored.dataSourceAccess("default"));
    }

    @Test
    void versionIdentityHistoryCoversTheRunningEngineLifetime() throws IOException {
        Path file = write("version-history.yml", simplePolicy("v1", "ALLOW", true, true));
        YamlPolicyEngine engine = engine(file);
        PolicySnapshot v1 = engine.acquireSnapshot();

        Files.writeString(file, simplePolicy("v2", "DENY", false, true));
        PolicySnapshot v2 = engine.acquireSnapshot();
        assertNotEquals(v1.snapshotId(), v2.snapshotId());

        Files.writeString(file, simplePolicy("v1", "DENY", false, true));
        SecurityAccessException conflict = assertThrows(
                SecurityAccessException.class, engine::acquireSnapshot);

        assertEquals(SecurityErrorCode.POLICY_VERSION_CONFLICT, conflict.error());
    }

    @Test
    void differentVersionsAllowEitherSameOrDifferentContent() throws IOException {
        Path file = write("allowed-version-transitions.yml",
                simplePolicy("v1", "ALLOW", true, true));
        YamlPolicyEngine engine = engine(file);
        PolicySnapshot v1ContentA = engine.acquireSnapshot();

        Files.writeString(file, simplePolicy("v2", "ALLOW", true, true));
        PolicySnapshot v2ContentA = engine.acquireSnapshot();
        assertEquals(v1ContentA.snapshotId(), v2ContentA.snapshotId());

        Files.writeString(file, simplePolicy("v3", "DENY", false, true));
        PolicySnapshot v3ContentB = engine.acquireSnapshot();
        assertNotEquals(v2ContentA.snapshotId(), v3ContentB.snapshotId());
    }

    private PolicySnapshot.AuthorizationGrant grant(
            String principal,
            String tool,
            String dataSource,
            OperationKind operation) {
        return new PolicySnapshot.AuthorizationGrant(principal, tool, dataSource, operation);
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

    private Path write(String name, String content) throws IOException {
        Path file = temporaryDirectory.resolve(name);
        Files.writeString(file, content);
        return file;
    }

    private String simplePolicy(
            String version,
            String access,
            boolean grant,
            boolean explicitEmptyDatabases) {
        String databases = explicitEmptyDatabases ? "    databases: {}\n" : "";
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
                %sauthorizations:
                %s""".formatted(version, access, databases, authorizations.indent(2));
    }

    private String reorderedSimplePolicy(String version, String access, boolean grant) {
        String authorizations = grant
                ? """
                  - operations: [TOOL_EXECUTE]
                    datasource: default
                    tool: fake_tool
                    principal: allowed
                """
                : "[]\n";
        return """
                tools: [fake_tool]
                authorizations:
                %sprincipals: [allowed]
                datasources:
                  default: {databases: {}, access: %s}
                version: "%s"
                """.formatted(authorizations.indent(2), access, version);
    }

    private String orderedPolicy(String version) {
        return """
                version: "%s"
                principals: [alice, bob]
                tools: [sql, metadata]
                datasources:
                  alpha: {access: ALLOW, databases: {}}
                  zeta: {access: DENY}
                authorizations:
                  - principal: alice
                    tool: sql
                    datasource: alpha
                    operations: [TOOL_EXECUTE, SQL_QUERY]
                  - principal: bob
                    tool: metadata
                    datasource: zeta
                    operations: [METADATA_READ, TOOL_EXECUTE]
                """.formatted(version);
    }

    private String reorderedPolicy(String version) {
        return """
                authorizations:
                  - operations: [TOOL_EXECUTE, METADATA_READ]
                    datasource: zeta
                    tool: metadata
                    principal: bob
                  - operations: [SQL_QUERY, TOOL_EXECUTE]
                    datasource: alpha
                    tool: sql
                    principal: alice
                datasources:
                  zeta: {access: DENY, databases: {}}
                  alpha: {databases: {}, access: ALLOW}
                tools: [metadata, sql]
                principals: [bob, alice]
                version: "%s"
                """.formatted(version);
    }
}
