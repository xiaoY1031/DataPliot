package com.example.harness.security;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 一次安全调用固定使用的不可变策略快照。 */
public final class PolicySnapshot {

    private final PolicyVersion version;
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
        this.loadedAt = Objects.requireNonNull(loadedAt, "loadedAt");
    }

    public PolicyVersion version() {
        return version;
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
    }
}
