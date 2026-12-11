package com.example.harness.security.gateway;

import com.example.harness.security.AuthorizationDecision;
import com.example.harness.security.OperationKind;
import com.example.harness.security.PolicyEngine;
import com.example.harness.security.PolicySnapshot;
import com.example.harness.security.SecurityAccessException;
import com.example.harness.security.SecurityAuditEvent;
import com.example.harness.security.SecurityAuditLogger;
import com.example.harness.security.SecurityAuditOutcome;
import com.example.harness.security.SecurityAuditStage;
import com.example.harness.security.SecurityContext;
import com.example.harness.security.SecurityErrorCode;
import com.example.harness.security.ToolAuthorizer;
import com.example.harness.tool.ChartGenerationProperties;
import com.example.harness.tool.PythonAnalysisProperties;
import com.example.harness.tool.ReadonlySqlValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.regex.Pattern;

/** 编排授权、策略、请求校验、批准执行和安全审计。 */
@Component
public final class DefaultSecurityGateway implements SecurityGateway {

    private static final Logger log = LoggerFactory.getLogger(DefaultSecurityGateway.class);

    public static final String EXECUTE_SQL_TOOL = "execute_readonly_sql";
    public static final String SAMPLE_TABLE_TOOL = "sample_table_data";
    static final int MAX_ROWS = 100;
    static final int QUERY_TIMEOUT_SECONDS = 10;
    static final int SAMPLE_MAX_ROWS = 10;
    static final int SAMPLE_QUERY_TIMEOUT_SECONDS = 5;

    private static final Pattern TABLE_NAME_PATTERN = Pattern.compile("[\\p{L}\\p{N}_$-]+");

    private final PolicyEngine policyEngine;
    private final ToolAuthorizer toolAuthorizer;
    private final DataSourceRegistry dataSourceRegistry;
    private final ReadonlySqlValidator sqlValidator;
    private final QueryExecutor queryExecutor;
    private final AnalysisQueryExecutor analysisQueryExecutor;
    private final MetadataExecutor metadataExecutor;
    private final SecurityAuditLogger auditLogger;
    private final PythonAnalysisProperties pythonProperties;
    private final ChartGenerationProperties chartProperties;

    public DefaultSecurityGateway(
            PolicyEngine policyEngine,
            ToolAuthorizer toolAuthorizer,
            DataSourceRegistry dataSourceRegistry,
            ReadonlySqlValidator sqlValidator,
            QueryExecutor queryExecutor,
            AnalysisQueryExecutor analysisQueryExecutor,
            MetadataExecutor metadataExecutor,
            SecurityAuditLogger auditLogger,
            PythonAnalysisProperties pythonProperties,
            ChartGenerationProperties chartProperties) {
        this.policyEngine = policyEngine;
        this.toolAuthorizer = toolAuthorizer;
        this.dataSourceRegistry = dataSourceRegistry;
        this.sqlValidator = sqlValidator;
        this.queryExecutor = queryExecutor;
        this.analysisQueryExecutor = analysisQueryExecutor;
        this.metadataExecutor = metadataExecutor;
        this.auditLogger = auditLogger;
        this.pythonProperties = pythonProperties;
        this.chartProperties = chartProperties;
    }

    @Override
    public GatewayResult<TabularResult> executeSql(
            SecurityContext context,
            SqlQueryRequest request) {
        OperationKind operation = OperationKind.SQL_QUERY;
        String expectedTool = request != null && request.kind() == SqlQueryRequest.Kind.TABLE_SAMPLE
                ? SAMPLE_TABLE_TOOL
                : EXECUTE_SQL_TOOL;
        GatewayResult<PolicySnapshot> authorization = authorize(
                context, expectedTool, operation);
        if (!authorization.success()) {
            return copyFailure(authorization);
        }
        PolicySnapshot snapshot = authorization.value();
        if (request == null) {
            return deny(
                    context, expectedTool, snapshot, operation,
                    "INVALID_SQL_REQUEST",
                    "SQL 查询请求无效");
        }
        if (request.kind() == SqlQueryRequest.Kind.TABLE_SAMPLE) {
            return executeSample(context, snapshot, operation, request);
        }
        return executeAdHocSql(context, snapshot, operation, request);
    }

    @Override
    public GatewayResult<AnalysisDataset> executeAnalysisSql(
            SecurityContext context,
            AnalysisQueryRequest request) {
        OperationKind operation = OperationKind.SQL_QUERY;
        String expectedTool = request == null
                ? context == null ? "analysis_query" : context.toolName()
                : request.expectedToolName();
        GatewayResult<PolicySnapshot> authorization = authorize(
                context, expectedTool, operation);
        if (!authorization.success()) {
            return copyFailure(authorization);
        }
        PolicySnapshot snapshot = authorization.value();
        if (request == null) {
            return deny(
                    context, expectedTool, snapshot, operation,
                    "INVALID_ANALYSIS_QUERY_REQUEST",
                    "分析查询请求无效");
        }

        ReadonlySqlValidator.ValidatedQuery validatedQuery;
        try {
            validatedQuery = sqlValidator.validate(request.sql());
        } catch (ReadonlySqlValidator.SqlValidationException e) {
            return deny(
                    context, expectedTool, snapshot, operation,
                    e.errorCode(), e.getMessage());
        } catch (RuntimeException e) {
            return deny(
                    context, expectedTool, snapshot, operation,
                    "SQL_PARSE_ERROR", "无法明确验证 SQL 安全性");
        }
        if (!validatedQuery.maskedColumnIndexes().isEmpty()) {
            return deny(
                    context, expectedTool, snapshot, operation,
                    request.purpose().sensitiveFieldErrorCode(),
                    request.purpose().sensitiveFieldMessage());
        }

        ApprovedAnalysisQueryPlan plan;
        try {
            plan = approvedAnalysisPlan(context, snapshot, request, validatedQuery);
        } catch (RuntimeException e) {
            return deny(
                    context, expectedTool, snapshot, operation,
                    "ANALYSIS_QUERY_CONFIGURATION_INVALID",
                    "分析查询资源限制配置无效");
        }
        if (!record(auditEvent(
                context, expectedTool, snapshot, operation,
                true, null, SecurityAuditOutcome.ALLOWED))) {
            return auditUnavailable();
        }

        GatewayResult<AnalysisDataset> result;
        try {
            result = analysisQueryExecutor.execute(plan);
        } catch (RuntimeException e) {
            result = GatewayResult.failure(
                    "SQL_EXECUTION_ERROR",
                    "只读 SQL 执行失败，请检查 SQL 语法、字段名称和数据库访问权限。");
        }
        return finishExecution(context, expectedTool, snapshot, operation, result);
    }

    @Override
    public GatewayResult<MetadataResult> readMetadata(
            SecurityContext context,
            MetadataRequest request) {
        OperationKind operation = OperationKind.METADATA_READ;
        String expectedTool = request == null || request.type() == null
                ? context == null ? "metadata_read" : context.toolName()
                : request.type().toolName();
        GatewayResult<PolicySnapshot> authorization = authorize(
                context, expectedTool, operation);
        if (!authorization.success()) {
            return copyFailure(authorization);
        }
        PolicySnapshot snapshot = authorization.value();
        GatewayResult<MetadataResult> invalid = validateMetadataRequest(
                context, expectedTool, snapshot, operation, request);
        if (invalid != null) {
            return invalid;
        }

        if (!record(auditEvent(
                context, expectedTool, snapshot, operation,
                true, null, SecurityAuditOutcome.ALLOWED))) {
            return auditUnavailable();
        }
        GatewayResult<MetadataResult> result;
        try {
            result = metadataExecutor.execute(new ApprovedMetadataPlan(
                    context.dataSourceId(), snapshot.version(), snapshot.snapshotId(), request));
        } catch (RuntimeException e) {
            result = GatewayResult.failure(
                    "DATABASE_METADATA_ERROR",
                    "读取数据库元信息失败，请检查数据库连接和元信息访问权限。");
        }
        return finishExecution(context, expectedTool, snapshot, operation, result);
    }

    private GatewayResult<TabularResult> executeAdHocSql(
            SecurityContext context,
            PolicySnapshot snapshot,
            OperationKind operation,
            SqlQueryRequest request) {

        ReadonlySqlValidator.ValidatedQuery validatedQuery;
        try {
            validatedQuery = sqlValidator.validate(request.sql());
        } catch (ReadonlySqlValidator.SqlValidationException e) {
            return deny(
                    context, EXECUTE_SQL_TOOL, snapshot, operation,
                    e.errorCode(), e.getMessage());
        } catch (RuntimeException e) {
            return deny(
                    context, EXECUTE_SQL_TOOL, snapshot, operation,
                    "SQL_PARSE_ERROR",
                    "无法明确验证 SQL 安全性");
        }

        ApprovedQueryPlan plan = new ApprovedQueryPlan(
                context.dataSourceId(),
                snapshot.version(),
                snapshot.snapshotId(),
                validatedQuery,
                MAX_ROWS,
                QUERY_TIMEOUT_SECONDS,
                QueryResultSpec.standard());
        return executePlan(context, EXECUTE_SQL_TOOL, snapshot, operation, plan, false);
    }

    private ApprovedAnalysisQueryPlan approvedAnalysisPlan(
            SecurityContext context,
            PolicySnapshot snapshot,
            AnalysisQueryRequest request,
            ReadonlySqlValidator.ValidatedQuery validatedQuery) {
        if (request.purpose() == AnalysisQueryRequest.Purpose.PYTHON) {
            return new ApprovedAnalysisQueryPlan(
                    context.dataSourceId(),
                    snapshot.version(),
                    snapshot.snapshotId(),
                    validatedQuery,
                    request.purpose(),
                    pythonProperties.getMaxInputRows(),
                    pythonProperties.getMaxInputBytes(),
                    pythonProperties.getQueryTimeoutSeconds());
        }
        return new ApprovedAnalysisQueryPlan(
                context.dataSourceId(),
                snapshot.version(),
                snapshot.snapshotId(),
                validatedQuery,
                request.purpose(),
                chartProperties.getMaxInputRows(),
                chartProperties.getMaxInputBytes(),
                chartProperties.getQueryTimeoutSeconds());
    }

    private GatewayResult<TabularResult> executeSample(
            SecurityContext context,
            PolicySnapshot snapshot,
            OperationKind operation,
            SqlQueryRequest request) {
        if (!isValidTableName(request.tableName())) {
            return deny(
                    context, SAMPLE_TABLE_TOOL, snapshot, operation,
                    "INVALID_TABLE_NAME",
                    "table_name 必须是 1 到 64 个字符的合法表名，只能包含字母、数字、下划线、美元符号或连字符。");
        }
        if (request.sampleLimit() < 1 || request.sampleLimit() > SAMPLE_MAX_ROWS) {
            return deny(
                    context, SAMPLE_TABLE_TOOL, snapshot, operation,
                    "INVALID_SAMPLE_LIMIT", "limit 必须在 1 到 10 之间。");
        }
        if (!record(auditEvent(
                context, SAMPLE_TABLE_TOOL, snapshot, operation,
                true, null, SecurityAuditOutcome.ALLOWED))) {
            return auditUnavailable();
        }

        GatewayResult<SampleQueryPreparation> preparation;
        try {
            preparation = metadataExecutor.prepareSample(new ApprovedSamplePlan(
                    context.dataSourceId(), snapshot.version(), snapshot.snapshotId(),
                    request.tableName(), request.sampleLimit()));
        } catch (RuntimeException e) {
            preparation = GatewayResult.failure(
                    "SAMPLE_QUERY_ERROR",
                    "读取表样本失败，请检查数据库连接和账号的只读访问权限。");
        }
        if (preparation == null) {
            preparation = GatewayResult.failure(
                    "SAMPLE_QUERY_ERROR", "样本查询规划器未返回结果");
        }
        if (!preparation.success()) {
            return finishExecution(
                    context, SAMPLE_TABLE_TOOL, snapshot, operation,
                    copyFailure(preparation));
        }

        SampleQueryPreparation prepared = preparation.value();
        ReadonlySqlValidator.ValidatedQuery validatedQuery;
        try {
            validatedQuery = sqlValidator.validate(prepared.sql());
        } catch (ReadonlySqlValidator.SqlValidationException e) {
            return finishExecution(
                    context, SAMPLE_TABLE_TOOL, snapshot, operation,
                    GatewayResult.failure(e.errorCode(), e.getMessage()));
        } catch (RuntimeException e) {
            return finishExecution(
                    context, SAMPLE_TABLE_TOOL, snapshot, operation,
                    GatewayResult.failure(
                            "SQL_PARSE_ERROR", "无法明确验证样本 SQL 安全性"));
        }

        ApprovedQueryPlan plan = new ApprovedQueryPlan(
                context.dataSourceId(),
                snapshot.version(),
                snapshot.snapshotId(),
                validatedQuery,
                prepared.limit(),
                SAMPLE_QUERY_TIMEOUT_SECONDS,
                QueryResultSpec.sample(
                        prepared.tableName(),
                        prepared.limit(),
                        prepared.excludedColumns()));
        return executePlan(context, SAMPLE_TABLE_TOOL, snapshot, operation, plan, true);
    }

    private GatewayResult<TabularResult> executePlan(
            SecurityContext context,
            String expectedTool,
            PolicySnapshot snapshot,
            OperationKind operation,
            ApprovedQueryPlan plan,
            boolean alreadyAudited) {
        if (!alreadyAudited && !record(auditEvent(
                context, expectedTool, snapshot, operation,
                true, null, SecurityAuditOutcome.ALLOWED))) {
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
        return finishExecution(context, expectedTool, snapshot, operation, result);
    }

    private GatewayResult<PolicySnapshot> authorize(
            SecurityContext context,
            String expectedTool,
            OperationKind operation) {
        if (context == null || context.principal() == null) {
            return deny(
                    context, expectedTool, null, operation,
                    SecurityErrorCode.CONTEXT_REQUIRED);
        }
        if (!expectedTool.equals(context.toolName())) {
            return deny(
                    context, expectedTool, null, operation,
                    SecurityErrorCode.CONTEXT_MISMATCH);
        }

        PolicySnapshot snapshot;
        try {
            snapshot = policyEngine.acquireSnapshot();
        } catch (SecurityAccessException e) {
            return deny(context, expectedTool, null, operation, e.error());
        } catch (RuntimeException e) {
            return deny(
                    context, expectedTool, null, operation,
                    SecurityErrorCode.POLICY_UNAVAILABLE);
        }
        if (snapshot == null) {
            return deny(
                    context, expectedTool, null, operation,
                    SecurityErrorCode.POLICY_UNAVAILABLE);
        }

        AuthorizationDecision toolEntryDecision;
        try {
            toolEntryDecision = toolAuthorizer.authorize(
                    context, OperationKind.TOOL_EXECUTE, snapshot);
        } catch (SecurityAccessException e) {
            return deny(
                    context, expectedTool, snapshot, OperationKind.TOOL_EXECUTE,
                    e.error());
        } catch (RuntimeException e) {
            return deny(
                    context, expectedTool, snapshot, OperationKind.TOOL_EXECUTE,
                    SecurityErrorCode.AUTHORIZATION_FAILED);
        }
        if (toolEntryDecision == null) {
            return deny(
                    context, expectedTool, snapshot, OperationKind.TOOL_EXECUTE,
                    SecurityErrorCode.AUTHORIZATION_FAILED);
        }
        if (!toolEntryDecision.allowed()) {
            return deny(
                    context, expectedTool, snapshot, OperationKind.TOOL_EXECUTE,
                    toolEntryDecision.denialReason());
        }
        AuthorizationDecision operationDecision;
        try {
            operationDecision = toolAuthorizer.authorize(context, operation, snapshot);
        } catch (SecurityAccessException e) {
            return deny(context, expectedTool, snapshot, operation, e.error());
        } catch (RuntimeException e) {
            return deny(
                    context, expectedTool, snapshot, operation,
                    SecurityErrorCode.AUTHORIZATION_FAILED);
        }
        if (operationDecision == null) {
            return deny(
                    context, expectedTool, snapshot, operation,
                    SecurityErrorCode.AUTHORIZATION_FAILED);
        }
        if (!operationDecision.allowed()) {
            return deny(
                    context, expectedTool, snapshot, operation,
                    operationDecision.denialReason());
        }
        AuthorizationDecision resourceDecision;
        try {
            resourceDecision = policyEngine.authorizeDataSource(context, snapshot);
        } catch (SecurityAccessException e) {
            return deny(context, expectedTool, snapshot, operation, e.error());
        } catch (RuntimeException e) {
            return deny(
                    context, expectedTool, snapshot, operation,
                    SecurityErrorCode.AUTHORIZATION_FAILED);
        }
        if (resourceDecision == null) {
            return deny(
                    context, expectedTool, snapshot, operation,
                    SecurityErrorCode.AUTHORIZATION_FAILED);
        }
        if (!resourceDecision.allowed()) {
            return deny(
                    context, expectedTool, snapshot, operation,
                    resourceDecision.denialReason());
        }
        boolean registered;
        try {
            registered = dataSourceRegistry.contains(context.dataSourceId());
        } catch (RuntimeException e) {
            return deny(
                    context, expectedTool, snapshot, operation,
                    SecurityErrorCode.AUTHORIZATION_FAILED);
        }
        if (!registered) {
            return deny(
                    context, expectedTool, snapshot, operation,
                    SecurityErrorCode.DATASOURCE_UNKNOWN);
        }
        return GatewayResult.success(snapshot);
    }

    private GatewayResult<MetadataResult> validateMetadataRequest(
            SecurityContext context,
            String expectedTool,
            PolicySnapshot snapshot,
            OperationKind operation,
            MetadataRequest request) {
        if (request == null || request.type() == null) {
            return deny(
                    context, expectedTool, snapshot, operation,
                    "INVALID_METADATA_REQUEST", "元数据读取请求无效");
        }
        if (request.type() == MetadataRequest.Type.DESCRIBE_TABLE
                && !isValidTableName(request.tableName())) {
            return deny(
                    context, expectedTool, snapshot, operation,
                    "INVALID_TABLE_NAME",
                    "table_name 必须是 1 到 64 个字符的合法表名，只能包含字母、数字、下划线、美元符号或连字符。");
        }
        if (request.type() == MetadataRequest.Type.SEARCH_SCHEMA
                && !areValidKeywords(request.keywords())) {
            return deny(
                    context, expectedTool, snapshot, operation,
                    "INVALID_KEYWORDS",
                    "keywords 必须包含 1 到 20 个非空字符串，每个关键词最长 64 个字符。");
        }
        return null;
    }

    private boolean isValidTableName(String tableName) {
        return tableName != null
                && !tableName.isBlank()
                && tableName.equals(tableName.trim())
                && tableName.codePointCount(0, tableName.length()) <= 64
                && TABLE_NAME_PATTERN.matcher(tableName).matches();
    }

    private boolean areValidKeywords(java.util.List<String> keywords) {
        if (keywords == null || keywords.isEmpty() || keywords.size() > 20) {
            return false;
        }
        for (String keyword : keywords) {
            if (keyword == null
                    || keyword.isBlank()
                    || keyword.trim().codePointCount(0, keyword.trim().length()) > 64
                    || keyword.codePoints().noneMatch(Character::isLetterOrDigit)) {
                return false;
            }
        }
        return true;
    }

    private <T> GatewayResult<T> finishExecution(
            SecurityContext context,
            String expectedTool,
            PolicySnapshot snapshot,
            OperationKind operation,
            GatewayResult<T> result) {
        if (result == null) {
            result = GatewayResult.failure(
                    "DATABASE_EXECUTION_ERROR", "数据库执行器未返回结果");
        }
        if (!record(auditEvent(
                context, expectedTool, snapshot, operation,
                true,
                result.success() ? null : result.errorCode(),
                result.success()
                        ? SecurityAuditOutcome.ALLOWED
                        : SecurityAuditOutcome.EXECUTION_FAILED,
                SecurityAuditStage.GATEWAY_DATABASE_EXECUTION))) {
            log.error(
                    "数据库完成审计不可用 tool={} taskId={} toolCallId={} requestId={} "
                            + "businessSuccess={} businessErrorCode={} automaticRetryProhibited=true",
                    expectedTool,
                    context == null ? null : context.taskId(),
                    context == null ? null : context.toolCallId(),
                    context == null ? null : context.requestId(),
                    result.success(),
                    result.errorCode());
            return auditCompletionUnavailable();
        }
        return result;
    }

    private <T> GatewayResult<T> deny(
            SecurityContext context,
            String expectedTool,
            PolicySnapshot snapshot,
            OperationKind operation,
            SecurityErrorCode error) {
        return deny(
                context, expectedTool, snapshot, operation,
                error.code(), error.publicMessage());
    }

    private <T> GatewayResult<T> deny(
            SecurityContext context,
            String expectedTool,
            PolicySnapshot snapshot,
            OperationKind operation,
            String errorCode,
            String message) {
        record(auditEvent(
                context, expectedTool, snapshot, operation,
                false, errorCode, SecurityAuditOutcome.DENIED));
        return GatewayResult.failure(errorCode, message);
    }

    private boolean record(SecurityAuditEvent event) {
        try {
            auditLogger.record(event);
            return true;
        } catch (RuntimeException e) {
            log.error(
                    "安全审计写入失败 outcome={} errorCode={} tool={} taskId={} toolCallId={} "
                            + "requestId={} exceptionType={}",
                    event.outcome(), event.errorCode(), event.toolName(), event.taskId(),
                    event.toolCallId(), event.requestId(), e.getClass().getSimpleName());
            return false;
        }
    }

    private <T> GatewayResult<T> auditUnavailable() {
        return GatewayResult.failure(
                SecurityErrorCode.AUDIT_UNAVAILABLE.code(),
                SecurityErrorCode.AUDIT_UNAVAILABLE.publicMessage());
    }

    private <T> GatewayResult<T> auditCompletionUnavailable() {
        return GatewayResult.failure(
                SecurityErrorCode.AUDIT_COMPLETION_UNAVAILABLE.code(),
                SecurityErrorCode.AUDIT_COMPLETION_UNAVAILABLE.publicMessage());
    }

    private <T, U> GatewayResult<T> copyFailure(GatewayResult<U> result) {
        return GatewayResult.failure(result.errorCode(), result.message());
    }

    private SecurityAuditEvent auditEvent(
            SecurityContext context,
            String expectedTool,
            PolicySnapshot snapshot,
            OperationKind operation,
            boolean authorized,
            String errorCode,
            SecurityAuditOutcome outcome) {
        return auditEvent(
                context,
                expectedTool,
                snapshot,
                operation,
                authorized,
                errorCode,
                outcome,
                SecurityAuditStage.GATEWAY_DATABASE);
    }

    private SecurityAuditEvent auditEvent(
            SecurityContext context,
            String expectedTool,
            PolicySnapshot snapshot,
            OperationKind operation,
            boolean authorized,
            String errorCode,
            SecurityAuditOutcome outcome,
            SecurityAuditStage stage) {
        return new SecurityAuditEvent(
                context == null ? null : context.principal().id(),
                context == null ? expectedTool : context.toolName(),
                context == null ? null : context.dataSourceId(),
                context == null ? null : context.taskId(),
                context == null ? null : context.toolCallId(),
                context == null ? null : context.requestId(),
                stage,
                operation,
                snapshot == null ? null : snapshot.version().value(),
                snapshot == null ? null : snapshot.snapshotId().value(),
                authorized,
                Instant.now(),
                errorCode,
                outcome);
    }
}
