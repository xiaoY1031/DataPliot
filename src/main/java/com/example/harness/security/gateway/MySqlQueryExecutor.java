package com.example.harness.security.gateway;

import com.example.harness.security.SecurityErrorCode;
import com.example.harness.tool.DatabaseResultSetMapper;
import com.example.harness.tool.ReadonlySqlValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Set;

/** MySQL 只读查询执行器；不暴露接收裸 SQL 的公共入口。 */
@Component
public final class MySqlQueryExecutor implements QueryExecutor {

    private static final Set<String> SYSTEM_DATABASES = Set.of(
            "information_schema", "mysql", "performance_schema", "sys");

    private final ConfiguredDataSourceRegistry dataSourceRegistry;
    private final ReadonlySqlValidator validator;
    private final DatabaseResultSetMapper resultSetMapper;
    private final ObjectMapper objectMapper;

    public MySqlQueryExecutor(
            ConfiguredDataSourceRegistry dataSourceRegistry,
            ReadonlySqlValidator validator,
            DatabaseResultSetMapper resultSetMapper,
            ObjectMapper objectMapper) {
        this.dataSourceRegistry = dataSourceRegistry;
        this.validator = validator;
        this.resultSetMapper = resultSetMapper;
        this.objectMapper = objectMapper;
    }

    @Override
    public GatewayResult<TabularResult> execute(ApprovedQueryPlan plan) {
        if (plan == null) {
            return GatewayResult.failure(
                    "SECURITY_GATEWAY_INVALID_PLAN", "数据库查询未通过安全批准");
        }
        DataSource dataSource = dataSourceRegistry.resolve(plan.dataSourceId());
        if (dataSource == null) {
            return GatewayResult.failure(
                    SecurityErrorCode.DATASOURCE_UNKNOWN.code(),
                    SecurityErrorCode.DATASOURCE_UNKNOWN.publicMessage());
        }

        try (Connection connection = openValidatedConnection(dataSource, plan);
             Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(plan.queryTimeoutSeconds());
            statement.setMaxRows(plan.maxRows() + 1);
            statement.setFetchSize(plan.maxRows() + 1);
            try (ResultSet resultSet = statement.executeQuery(plan.query().sql())) {
                ObjectNode content = plan.resultSpec().createContent(objectMapper);
                resultSetMapper.map(
                        resultSet,
                        content,
                        plan.maxRows(),
                        plan.query().maskedColumnIndexes(),
                        plan.resultSpec().rowCountField());
                return GatewayResult.success(new TabularResult(content.toString()));
            }
        } catch (QueryExecutionException e) {
            return GatewayResult.failure(e.errorCode(), e.getMessage());
        } catch (SQLException e) {
            return databaseFailure(e, plan.queryTimeoutSeconds());
        } catch (RuntimeException e) {
            return GatewayResult.failure(
                    "SQL_EXECUTION_ERROR",
                    "只读 SQL 执行失败，请检查 SQL 语法、字段名称和数据库访问权限。");
        }
    }

    private Connection openValidatedConnection(
            DataSource dataSource,
            ApprovedQueryPlan plan) throws QueryExecutionException {
        Connection connection;
        try {
            connection = dataSource.getConnection();
        } catch (SQLException | RuntimeException e) {
            throw new QueryExecutionException(
                    "DATABASE_CONNECTION_ERROR",
                    "无法连接配置的数据源，请检查数据库服务、网络和本地数据源配置。");
        }
        boolean accepted = false;
        try {
            String catalog = connection.getCatalog();
            if (catalog == null || catalog.isBlank()) {
                throw new QueryExecutionException(
                        "DATABASE_NOT_SELECTED",
                        "未选择数据库，请配置 DATAPILOT_DB_NAME 后重启应用。");
            }
            if (SYSTEM_DATABASES.contains(catalog.toLowerCase(Locale.ROOT))) {
                throw new QueryExecutionException(
                        "SYSTEM_DATABASE_NOT_ALLOWED",
                        "不允许查询 MySQL 系统数据库，请将 DATAPILOT_DB_NAME 配置为业务数据库。");
            }
            String catalogError = validator.validateCatalogReferences(plan.query(), catalog);
            if (catalogError != null) {
                throw new QueryExecutionException(
                        "CROSS_DATABASE_ACCESS_REJECTED", catalogError);
            }
            connection.setReadOnly(true);
            accepted = true;
            return connection;
        } catch (SQLException e) {
            throw new QueryExecutionException(
                    "SQL_EXECUTION_ERROR", "无法准备只读数据库连接。");
        } finally {
            if (!accepted) {
                try {
                    connection.close();
                } catch (SQLException ignored) {
                    // 原始安全错误优先。
                }
            }
        }
    }

    private GatewayResult<TabularResult> databaseFailure(
            SQLException exception,
            int timeoutSeconds) {
        if (isTimeout(exception)) {
            return GatewayResult.failure(
                    "QUERY_TIMEOUT", "查询执行超过 " + timeoutSeconds + " 秒，已终止。");
        }
        if (exception.getSQLState() != null && exception.getSQLState().startsWith("42")) {
            return GatewayResult.failure(
                    "SQL_SYNTAX_ERROR", "SQL 语法、表名或字段名无效，请根据数据库结构修正查询。");
        }
        return GatewayResult.failure(
                "SQL_EXECUTION_ERROR",
                "只读 SQL 执行失败，请检查 SQL 语法、字段名称和数据库访问权限。");
    }

    private boolean isTimeout(SQLException exception) {
        Throwable current = exception;
        while (current != null) {
            if (current instanceof SQLTimeoutException) {
                return true;
            }
            current = current.getCause();
        }
        String state = exception.getSQLState();
        return "S1T00".equalsIgnoreCase(state)
                || "HYT00".equalsIgnoreCase(state)
                || "HYT01".equalsIgnoreCase(state)
                || exception.getErrorCode() == 3024
                || exception.getErrorCode() == 1317;
    }

    private static final class QueryExecutionException extends Exception {
        private final String errorCode;

        private QueryExecutionException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        private String errorCode() {
            return errorCode;
        }
    }
}
