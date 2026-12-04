package com.example.harness.security.gateway;

import com.example.harness.security.AuthorizationDecision;
import com.example.harness.security.OperationKind;
import com.example.harness.security.PolicyEngine;
import com.example.harness.security.PolicySnapshot;
import com.example.harness.security.SecurityAccessException;
import com.example.harness.security.SecurityAuditEvent;
import com.example.harness.security.SecurityAuditLogger;
import com.example.harness.security.SecurityAuditOutcome;
import com.example.harness.security.SecurityContext;
import com.example.harness.security.SecurityErrorCode;
import com.example.harness.security.ToolAuthorizer;
import com.example.harness.tool.ReadonlySqlValidator;
import org.springframework.stereotype.Component;

import java.time.Instant;

/** 编排授权、策略、SQL 校验、批准执行和安全审计。 */
@Component
public final class DefaultSecurityGateway implements SecurityGateway {

    public static final String EXECUTE_SQL_TOOL = "execute_readonly_sql";
    static final int MAX_ROWS = 100;
    static final int QUERY_TIMEOUT_SECONDS = 10;

    private final PolicyEngine policyEngine;
    private final ToolAuthorizer toolAuthorizer;
    private final DataSourceRegistry dataSourceRegistry;
    private final ReadonlySqlValidator sqlValidator;
    private final QueryExecutor queryExecutor;
    private final SecurityAuditLogger auditLogger;

    public DefaultSecurityGateway(
            PolicyEngine policyEngine,
            ToolAuthorizer toolAuthorizer,
            DataSourceRegistry dataSourceRegistry,
            ReadonlySqlValidator sqlValidator,
            QueryExecutor queryExecutor,
            SecurityAuditLogger auditLogger) {
        this.policyEngine = policyEngine;
        this.toolAuthorizer = toolAuthorizer;
        this.dataSourceRegistry = dataSourceRegistry;
        this.sqlValidator = sqlValidator;
        this.queryExecutor = queryExecutor;
        this.auditLogger = auditLogger;
    }

    @Override
    public GatewayResult<TabularResult> executeSql(
            SecurityContext context,
            SqlQueryRequest request) {
        OperationKind operation = OperationKind.SQL_QUERY;
        if (context == null || context.principal() == null) {
            return deny(context, null, operation, SecurityErrorCode.CONTEXT_REQUIRED);
        }
        if (!EXECUTE_SQL_TOOL.equals(context.toolName())) {
            return deny(context, null, operation, SecurityErrorCode.CONTEXT_MISMATCH);
        }

        PolicySnapshot snapshot;
        try {
            snapshot = policyEngine.acquireSnapshot();
        } catch (SecurityAccessException e) {
            return deny(context, null, operation, e.error());
        } catch (RuntimeException e) {
            return deny(context, null, operation, SecurityErrorCode.POLICY_UNAVAILABLE);
        }

        AuthorizationDecision toolDecision = toolAuthorizer.authorize(context, operation, snapshot);
        if (!toolDecision.allowed()) {
            return deny(context, snapshot, operation, toolDecision.denialReason());
        }
        AuthorizationDecision resourceDecision = policyEngine.authorizeDataSource(context, snapshot);
        if (!resourceDecision.allowed()) {
            return deny(context, snapshot, operation, resourceDecision.denialReason());
        }
        if (!dataSourceRegistry.contains(context.dataSourceId())) {
            return deny(context, snapshot, operation, SecurityErrorCode.DATASOURCE_UNKNOWN);
        }
        if (request == null) {
            return deny(
                    context,
                    snapshot,
                    operation,
                    "INVALID_SQL_REQUEST",
                    "SQL 查询请求无效");
        }

        ReadonlySqlValidator.ValidatedQuery validatedQuery;
        try {
            validatedQuery = sqlValidator.validate(request.sql());
        } catch (ReadonlySqlValidator.SqlValidationException e) {
            return deny(context, snapshot, operation, e.errorCode(), e.getMessage());
        } catch (RuntimeException e) {
            return deny(
                    context,
                    snapshot,
                    operation,
                    "SQL_PARSE_ERROR",
                    "无法明确验证 SQL 安全性");
        }

        ApprovedQueryPlan plan = new ApprovedQueryPlan(
                context.dataSourceId(),
                validatedQuery,
                MAX_ROWS,
                QUERY_TIMEOUT_SECONDS);
        if (!record(auditEvent(
                context,
                snapshot,
                operation,
                true,
                null,
                SecurityAuditOutcome.ALLOWED))) {
            return auditUnavailable();
        }

        GatewayResult<TabularResult> result;
        try {
            result = queryExecutor.execute(plan);
        } catch (RuntimeException e) {
            result = GatewayResult.failure(
                    "SQL_EXECUTION_ERROR",
                    "只读 SQL 执行失败，请检查 SQL 语法、字段名称和数据库访问权限。");
        }
        if (result == null) {
            result = GatewayResult.failure(
                    "SQL_EXECUTION_ERROR", "数据库执行器未返回结果");
        }
        if (!result.success()) {
            if (!record(auditEvent(
                    context,
                    snapshot,
                    operation,
                    true,
                    result.errorCode(),
                    SecurityAuditOutcome.EXECUTION_FAILED))) {
                return auditUnavailable();
            }
        }
        return result;
    }

    private GatewayResult<TabularResult> deny(
            SecurityContext context,
            PolicySnapshot snapshot,
            OperationKind operation,
            SecurityErrorCode error) {
        return deny(context, snapshot, operation, error.code(), error.publicMessage());
    }

    private GatewayResult<TabularResult> deny(
            SecurityContext context,
            PolicySnapshot snapshot,
            OperationKind operation,
            String errorCode,
            String message) {
        if (!record(auditEvent(
                context,
                snapshot,
                operation,
                false,
                errorCode,
                SecurityAuditOutcome.DENIED))) {
            return auditUnavailable();
        }
        return GatewayResult.failure(errorCode, message);
    }

    private boolean record(SecurityAuditEvent event) {
        try {
            auditLogger.record(event);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private GatewayResult<TabularResult> auditUnavailable() {
        return GatewayResult.failure(
                SecurityErrorCode.AUDIT_UNAVAILABLE.code(),
                SecurityErrorCode.AUDIT_UNAVAILABLE.publicMessage());
    }

    private SecurityAuditEvent auditEvent(
            SecurityContext context,
            PolicySnapshot snapshot,
            OperationKind operation,
            boolean authorized,
            String errorCode,
            SecurityAuditOutcome outcome) {
        return new SecurityAuditEvent(
                context == null ? null : context.principal().id(),
                context == null ? EXECUTE_SQL_TOOL : context.toolName(),
                context == null ? null : context.dataSourceId(),
                context == null ? null : context.requestId(),
                operation,
                snapshot == null ? null : snapshot.version().value(),
                authorized,
                Instant.now(),
                errorCode,
                outcome);
    }
}
