package com.example.harness.security.gateway;

import com.example.harness.tool.SensitiveFieldPolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;

/** Gateway 批准后的唯一 JDBC 元数据执行边界。 */
@Component
public final class JdbcMetadataExecutor implements MetadataExecutor {

    private final ConfiguredDataSourceRegistry dataSourceRegistry;
    private final ObjectMapper objectMapper;
    private final SensitiveFieldPolicy sensitiveFieldPolicy;

    public JdbcMetadataExecutor(
            ConfiguredDataSourceRegistry dataSourceRegistry,
            ObjectMapper objectMapper,
            SensitiveFieldPolicy sensitiveFieldPolicy) {
        this.dataSourceRegistry = dataSourceRegistry;
        this.objectMapper = objectMapper;
        this.sensitiveFieldPolicy = sensitiveFieldPolicy;
    }

    @Override
    public GatewayResult<MetadataResult> execute(ApprovedMetadataPlan plan) {
        if (plan == null) {
            return GatewayResult.failure(
                    "SECURITY_GATEWAY_INVALID_PLAN", "元数据访问未通过安全批准");
        }
        DataSource dataSource = dataSourceRegistry.resolve(plan.dataSourceId());
        if (dataSource == null) {
            return GatewayResult.failure(
                    "SECURITY_DATASOURCE_UNKNOWN", "数据源未授权或不存在");
        }
        MetadataRequest request = plan.request();
        return switch (request.type()) {
            case LIST_TABLES -> new JdbcListTablesOperation(
                    dataSource, objectMapper).execute();
            case DESCRIBE_TABLE -> new JdbcDescribeTableOperation(
                    dataSource, objectMapper).execute(request.tableName());
            case SEARCH_SCHEMA -> new JdbcSearchSchemaOperation(
                    dataSource, objectMapper).execute(request.keywords());
        };
    }

    @Override
    public GatewayResult<SampleQueryPreparation> prepareSample(ApprovedSamplePlan plan) {
        if (plan == null) {
            return GatewayResult.failure(
                    "SECURITY_GATEWAY_INVALID_PLAN", "样本查询未通过安全批准");
        }
        DataSource dataSource = dataSourceRegistry.resolve(plan.dataSourceId());
        if (dataSource == null) {
            return GatewayResult.failure(
                    "SECURITY_DATASOURCE_UNKNOWN", "数据源未授权或不存在");
        }
        return new JdbcSampleQueryPlanner(
                dataSource, sensitiveFieldPolicy).prepare(plan.tableName(), plan.limit());
    }
}
