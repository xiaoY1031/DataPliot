package com.example.harness.security;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/** 一次安全调用固定使用的不可变策略快照。 */
public final class PolicySnapshot {

    private final PolicyVersion version;
    private final SnapshotId snapshotId;
    private final Set<String> principals;
    private final Set<String> tools;
    private final Map<String, PolicyAccess> dataSources;
    private final Set<AuthorizationGrant> grants;
    private final Instant loadedAt;

    PolicySnapshot(
            PolicyVersion version,
            Set<String> principals,
            Set<String> tools,
            Map<String, PolicyAccess> dataSources,
            Set<AuthorizationGrant> grants,
            Instant loadedAt) {
        this.version = Objects.requireNonNull(version, "version");
        this.principals = Set.copyOf(principals);
        this.tools = Set.copyOf(tools);
        this.dataSources = Map.copyOf(dataSources);
        this.grants = Set.copyOf(grants);
        this.snapshotId = calculateSnapshotId(
                this.principals, this.tools, this.dataSources, this.grants);
        this.loadedAt = Objects.requireNonNull(loadedAt, "loadedAt");
    }

    public PolicyVersion version() {
        return version;
    }

    public SnapshotId snapshotId() {
        return snapshotId;
    }

    public Instant loadedAt() {
        return loadedAt;
    }

    public boolean knowsPrincipal(String principalId) {
        return principalId != null && principals.contains(principalId);
    }

    public boolean knowsTool(String toolName) {
        return toolName != null && tools.contains(toolName);
    }

    public boolean knowsDataSource(String dataSourceId) {
        return dataSourceId != null && dataSources.containsKey(dataSourceId);
    }

    public PolicyAccess dataSourceAccess(String dataSourceId) {
        return dataSources.getOrDefault(dataSourceId, PolicyAccess.DENY);
    }

    boolean allows(
            String principalId,
            String toolName,
            String dataSourceId,
            OperationKind operation) {
        return grants.contains(new AuthorizationGrant(
                principalId, toolName, dataSourceId, operation));
    }

    record AuthorizationGrant(
            String principalId,
            String toolName,
            String dataSourceId,
            OperationKind operation) {

        AuthorizationGrant {
            Objects.requireNonNull(principalId, "principalId");
            Objects.requireNonNull(toolName, "toolName");
            Objects.requireNonNull(dataSourceId, "dataSourceId");
            Objects.requireNonNull(operation, "operation");
        }
    }

    private static SnapshotId calculateSnapshotId(
            Set<String> principals,
            Set<String> tools,
            Map<String, PolicyAccess> dataSources,
            Set<AuthorizationGrant> grants) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            updateString(digest, "datapilot-policy-snapshot-v1");
            updateSortedStrings(digest, "principals", principals);
            updateSortedStrings(digest, "tools", tools);

            updateString(digest, "datasources");
            Map<String, PolicyAccess> sortedDataSources = new TreeMap<>(dataSources);
            updateInt(digest, sortedDataSources.size());
            for (Map.Entry<String, PolicyAccess> entry : sortedDataSources.entrySet()) {
                updateString(digest, entry.getKey());
                updateString(digest, entry.getValue().name());
            }

            updateString(digest, "authorizations");
            List<AuthorizationGrant> sortedGrants = new ArrayList<>(grants);
            sortedGrants.sort(Comparator
                    .comparing(AuthorizationGrant::principalId)
                    .thenComparing(AuthorizationGrant::toolName)
                    .thenComparing(AuthorizationGrant::dataSourceId)
                    .thenComparing(grant -> grant.operation().name()));
            updateInt(digest, sortedGrants.size());
            for (AuthorizationGrant grant : sortedGrants) {
                updateString(digest, grant.principalId());
                updateString(digest, grant.toolName());
                updateString(digest, grant.dataSourceId());
                updateString(digest, grant.operation().name());
            }
            return new SnapshotId("sha256:" + HexFormat.of().formatHex(digest.digest()));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("当前 Java 运行环境不支持 SHA-256", e);
        }
    }

    private static void updateSortedStrings(
            MessageDigest digest,
            String label,
            Set<String> values) {
        updateString(digest, label);
        List<String> sorted = values.stream().sorted().toList();
        updateInt(digest, sorted.size());
        sorted.forEach(value -> updateString(digest, value));
    }

    private static void updateString(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        updateInt(digest, bytes.length);
        digest.update(bytes);
    }

    private static void updateInt(MessageDigest digest, int value) {
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(value).array());
    }
}
