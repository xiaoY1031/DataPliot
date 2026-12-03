package com.example.harness.security;

import org.springframework.stereotype.Component;

/** 不支持通配符和角色继承的默认拒绝授权器。 */
@Component
public class ExactToolAuthorizer implements ToolAuthorizer {

    @Override
    public AuthorizationDecision authorize(
            SecurityContext context,
            OperationKind operation,
            PolicySnapshot snapshot) {
        if (context == null || context.principal() == null) {
            return AuthorizationDecision.deny(SecurityErrorCode.CONTEXT_REQUIRED);
        }
        if (!snapshot.knowsPrincipal(context.principal().id())) {
            return AuthorizationDecision.deny(SecurityErrorCode.PRINCIPAL_UNKNOWN);
        }
        if (!snapshot.knowsTool(context.toolName())) {
            return AuthorizationDecision.deny(SecurityErrorCode.TOOL_UNKNOWN);
        }
        if (!snapshot.knowsDataSource(context.dataSourceId())) {
            return AuthorizationDecision.deny(SecurityErrorCode.DATASOURCE_UNKNOWN);
        }
        if (operation == null || !snapshot.allows(
                context.principal().id(),
                context.toolName(),
                context.dataSourceId(),
                operation)) {
            return AuthorizationDecision.deny(SecurityErrorCode.OPERATION_NOT_AUTHORIZED);
        }
        return AuthorizationDecision.allow();
    }
}
