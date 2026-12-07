package com.example.harness.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 从受信任位置加载严格 YAML 策略；任何缺失或解析歧义都失败关闭。 */
@Component
public class YamlPolicyEngine implements PolicyEngine {

    private static final Set<String> ROOT_FIELDS = Set.of(
            "version", "principals", "tools", "datasources", "authorizations");
    /** 只有已经接入完整授权、执行和审计链路的操作才允许出现在策略中。 */
    private static final Set<OperationKind> ENFORCED_OPERATIONS = Set.of(
            OperationKind.TOOL_EXECUTE,
            OperationKind.SQL_QUERY,
            OperationKind.METADATA_READ);

    private final ResourceLoader resourceLoader;
    private final String policyLocation;
    private final SecurityAuditLogger auditLogger;
    private final Map<PolicyVersion, SnapshotId> snapshotIdsByVersion = new HashMap<>();
    private volatile PolicySnapshot currentSnapshot;

    @Autowired
    public YamlPolicyEngine(
            ResourceLoader resourceLoader,
            @Value("${datapilot.security.policy-location:}") String policyLocation,
            SecurityAuditLogger auditLogger) {
        this.resourceLoader = resourceLoader;
        this.policyLocation = policyLocation;
        this.auditLogger = auditLogger;
    }

    public YamlPolicyEngine(
            ResourceLoader resourceLoader,
            String policyLocation) {
        this(resourceLoader, policyLocation, event -> { });
    }

    @Override
    public synchronized PolicySnapshot acquireSnapshot() {
        try {
            PolicySnapshot loaded = loadSnapshot();
            validateVersionIdentity(loaded);
            currentSnapshot = loaded;
            return loaded;
        } catch (SecurityAccessException e) {
            PolicySnapshot retained = currentSnapshot;
            boolean auditRecorded = recordPolicyLoadFailure(e.error(), retained);
            if (retained != null && canRetainSnapshotAfter(e.error())) {
                if (!auditRecorded) {
                    throw new SecurityAccessException(SecurityErrorCode.AUDIT_UNAVAILABLE, e);
                }
                return retained;
            }
            throw e;
        }
    }

    private boolean canRetainSnapshotAfter(SecurityErrorCode error) {
        return error == SecurityErrorCode.POLICY_INVALID
                || error == SecurityErrorCode.POLICY_FEATURE_UNSUPPORTED;
    }

    private void validateVersionIdentity(PolicySnapshot candidate) {
        SnapshotId knownSnapshotId = snapshotIdsByVersion.get(candidate.version());
        if (knownSnapshotId != null && !knownSnapshotId.equals(candidate.snapshotId())) {
            throw new SecurityAccessException(
                    SecurityErrorCode.POLICY_VERSION_CONFLICT);
        }
        snapshotIdsByVersion.putIfAbsent(candidate.version(), candidate.snapshotId());
    }

    private boolean recordPolicyLoadFailure(
            SecurityErrorCode error,
            PolicySnapshot retained) {
        try {
            auditLogger.recordPolicyLoadFailure(new PolicyLoadAuditEvent(
                    retained == null ? null : retained.version().value(),
                    retained == null ? null : retained.snapshotId().value(),
                    Instant.now(),
                    error.code()));
            return true;
        } catch (RuntimeException auditFailure) {
            return false;
        }
    }

    private PolicySnapshot loadSnapshot() {
        if (policyLocation == null || policyLocation.isBlank()) {
            throw new SecurityAccessException(SecurityErrorCode.POLICY_UNAVAILABLE);
        }
        Resource resource = resourceLoader.getResource(policyLocation);
        if (!resource.exists() || !resource.isReadable()) {
            throw new SecurityAccessException(SecurityErrorCode.POLICY_UNAVAILABLE);
        }

        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        options.setCodePointLimit(1_000_000);
        Yaml yaml = new Yaml(new SafeConstructor(options));
        try (InputStream input = resource.getInputStream()) {
            return parseSnapshot(yaml.load(input));
        } catch (SecurityAccessException e) {
            throw e;
        } catch (IOException e) {
            throw new SecurityAccessException(SecurityErrorCode.POLICY_UNAVAILABLE, e);
        } catch (RuntimeException e) {
            throw new SecurityAccessException(SecurityErrorCode.POLICY_INVALID, e);
        }
    }

    @Override
    public AuthorizationDecision authorizeDataSource(
            SecurityContext context,
            PolicySnapshot snapshot) {
        if (context == null || snapshot == null) {
            return AuthorizationDecision.deny(SecurityErrorCode.CONTEXT_REQUIRED);
        }
        if (!snapshot.knowsDataSource(context.dataSourceId())) {
            return AuthorizationDecision.deny(SecurityErrorCode.DATASOURCE_UNKNOWN);
        }
        return snapshot.dataSourceAccess(context.dataSourceId()) == PolicyAccess.ALLOW
                ? AuthorizationDecision.allow()
                : AuthorizationDecision.deny(SecurityErrorCode.POLICY_DENIED);
    }

    private PolicySnapshot parseSnapshot(Object document) {
        Map<String, Object> root = stringMap(document, "root");
        rejectUnknownFields(root, ROOT_FIELDS, "root");

        PolicyVersion version = new PolicyVersion(requiredScalar(root.get("version"), "version"));
        Set<String> principals = stringSet(root.get("principals"), "principals");
        Set<String> tools = stringSet(root.get("tools"), "tools");
        Map<String, PolicyAccess> dataSources = parseDataSources(root.get("datasources"));
        Set<PolicySnapshot.AuthorizationGrant> grants = parseAuthorizations(
                root.get("authorizations"), principals, tools, dataSources.keySet());

        return new PolicySnapshot(
                version, principals, tools, dataSources, grants, Instant.now());
    }

    private Map<String, PolicyAccess> parseDataSources(Object value) {
        Map<String, Object> sourceNodes = stringMap(value, "datasources");
        Map<String, PolicyAccess> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : sourceNodes.entrySet()) {
            if (!SecurityContext.isLogicalDataSourceId(entry.getKey())) {
                throw invalid("datasources 包含非法逻辑标识符");
            }
            Map<String, Object> node = stringMap(entry.getValue(), "datasources." + entry.getKey());
            validateDataSourceNode(node, "datasources." + entry.getKey());
            result.put(entry.getKey(), parseAccess(node.get("access")));
        }
        if (result.isEmpty()) {
            throw invalid("datasources 不能为空");
        }
        return result;
    }

    private void validateDataSourceNode(Map<String, Object> node, String path) {
        rejectUnknownFields(node, Set.of("access", "databases"), path);
        parseAccess(node.get("access"));
        if (node.containsKey("databases")) {
            Map<String, Object> databases = stringMap(
                    node.get("databases"), path + ".databases");
            if (!databases.isEmpty()) {
                validateUnsupportedNamedChildren(
                        databases, "tables", path + ".databases");
                throw unsupported(path + ".databases 当前尚未实现");
            }
        }
    }

    private void validateUnsupportedNamedChildren(
            Map<String, Object> children,
            String childField,
            String path) {
        for (Map.Entry<String, Object> child : children.entrySet()) {
            String childPath = path + "." + child.getKey();
            Map<String, Object> childNode = stringMap(child.getValue(), childPath);
            Set<String> allowedFields = childField == null
                    ? Set.of("access")
                    : Set.of("access", childField);
            rejectUnknownFields(childNode, allowedFields, childPath);
            parseAccess(childNode.get("access"));
            if (childField != null && childNode.containsKey(childField)) {
                Map<String, Object> descendants = stringMap(
                        childNode.get(childField), childPath + "." + childField);
                validateUnsupportedNamedChildren(
                        descendants,
                        "tables".equals(childField) ? "columns" : null,
                        childPath + "." + childField);
            }
        }
    }

    private Set<PolicySnapshot.AuthorizationGrant> parseAuthorizations(
            Object value,
            Set<String> principals,
            Set<String> tools,
            Set<String> dataSources) {
        if (!(value instanceof List<?> entries)) {
            throw invalid("authorizations 必须是数组");
        }
        Set<PolicySnapshot.AuthorizationGrant> grants = new HashSet<>();
        for (Object entryValue : entries) {
            Map<String, Object> entry = stringMap(entryValue, "authorizations[]");
            rejectUnknownFields(entry,
                    Set.of("principal", "tool", "datasource", "operations"),
                    "authorizations[]");
            String principal = requiredScalar(entry.get("principal"), "principal");
            String tool = requiredScalar(entry.get("tool"), "tool");
            String dataSource = requiredScalar(entry.get("datasource"), "datasource");
            if (!principals.contains(principal)
                    || !tools.contains(tool)
                    || !dataSources.contains(dataSource)) {
                throw invalid("authorizations 引用了未声明的主体、工具或数据源");
            }
            Set<String> operations = stringSet(entry.get("operations"), "operations");
            for (String operationName : operations) {
                OperationKind operation;
                try {
                    operation = OperationKind.valueOf(operationName);
                } catch (IllegalArgumentException e) {
                    throw invalid("authorizations 包含未知操作");
                }
                if (!ENFORCED_OPERATIONS.contains(operation)) {
                    throw unsupported("authorizations 包含当前尚未执行的操作: " + operationName);
                }
                PolicySnapshot.AuthorizationGrant grant = new PolicySnapshot.AuthorizationGrant(
                        principal, tool, dataSource, operation);
                if (!grants.add(grant)) {
                    throw invalid("authorizations 包含重复授权");
                }
            }
        }
        return grants;
    }

    private PolicyAccess parseAccess(Object value) {
        String text = requiredScalar(value, "access");
        try {
            return PolicyAccess.valueOf(text);
        } catch (IllegalArgumentException e) {
            throw invalid("未知 access 值");
        }
    }

    private Set<String> stringSet(Object value, String path) {
        if (!(value instanceof List<?> list) || list.isEmpty()) {
            throw invalid(path + " 必须是非空数组");
        }
        Set<String> result = new LinkedHashSet<>();
        for (Object item : list) {
            String text = requiredScalar(item, path);
            if (text.contains("*")) {
                throw invalid(path + " 不允许通配符");
            }
            if (!result.add(text)) {
                throw invalid(path + " 包含重复值");
            }
        }
        return result;
    }

    private Map<String, Object> stringMap(Object value, String path) {
        if (!(value instanceof Map<?, ?> source)) {
            throw invalid(path + " 必须是对象");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            if (!(entry.getKey() instanceof String key) || key.isBlank()) {
                throw invalid(path + " 包含非法字段名");
            }
            result.put(key, entry.getValue());
        }
        return result;
    }

    private String requiredScalar(Object value, String path) {
        if (!(value instanceof String || value instanceof Number)) {
            throw invalid(path + " 必须是字符串或数字");
        }
        String text = value.toString().trim();
        if (text.isEmpty()) {
            throw invalid(path + " 不能为空");
        }
        return text;
    }

    private void rejectUnknownFields(
            Map<String, Object> values,
            Set<String> allowed,
            String path) {
        if (!allowed.containsAll(values.keySet())) {
            throw invalid(path + " 包含未知字段");
        }
    }

    private SecurityAccessException invalid(String detail) {
        return new SecurityAccessException(
                SecurityErrorCode.POLICY_INVALID,
                new IllegalArgumentException(detail));
    }

    private SecurityAccessException unsupported(String detail) {
        return new SecurityAccessException(
                SecurityErrorCode.POLICY_FEATURE_UNSUPPORTED,
                new IllegalArgumentException(detail));
    }
}
