package com.example.harness.security;

/** 加载不可变策略快照并执行当前阶段的数据源级资源决策。 */
public interface PolicyEngine {

    PolicySnapshot acquireSnapshot();

    AuthorizationDecision authorizeDataSource(
            SecurityContext context,
            PolicySnapshot snapshot);
}
