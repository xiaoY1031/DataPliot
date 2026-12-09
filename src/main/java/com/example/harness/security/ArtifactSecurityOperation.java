package com.example.harness.security;

/** Artifact 审计操作与数据库策略 OperationKind 分离，避免被误当成策略白名单能力。 */
public enum ArtifactSecurityOperation {
    CREATE,
    READ
}
