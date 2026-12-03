package com.example.harness.security;

/** 按主体、工具、逻辑数据源和操作执行精确授权。 */
public interface ToolAuthorizer {

    AuthorizationDecision authorize(
            SecurityContext context,
            OperationKind operation,
            PolicySnapshot snapshot);
}
