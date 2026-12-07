package com.example.harness.tool;

import com.example.harness.security.AuthorizationDecision;
import com.example.harness.security.PolicyEngine;
import com.example.harness.security.PolicySnapshot;
import com.example.harness.security.gateway.ConfiguredDataSourceRegistry;
import com.example.harness.security.gateway.DefaultSecurityGateway;
import com.example.harness.security.gateway.JdbcMetadataExecutor;
import com.example.harness.security.gateway.MySqlQueryExecutor;
import com.example.harness.security.gateway.SecurityGateway;
import com.example.harness.security.gateway.TestAnalysisExecutors;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.sql.DataSource;

final class DatabaseGatewayTestSupport {

    private DatabaseGatewayTestSupport() {
    }

    static SecurityGateway gateway(DataSource dataSource, ObjectMapper objectMapper) {
        return gateway(dataSource, objectMapper, SensitiveFieldPolicy.none(), 262_144);
    }

    static SecurityGateway gateway(
            DataSource dataSource,
            ObjectMapper objectMapper,
            SensitiveFieldPolicy sensitiveFieldPolicy,
            int maxResultBytes) {
        ConfiguredDataSourceRegistry registry = new ConfiguredDataSourceRegistry(
                dataSource, "default");
        ReadonlySqlValidator validator = new ReadonlySqlValidator(sensitiveFieldPolicy);
        DatabaseResultSetMapper mapper = new DatabaseResultSetMapper(
                objectMapper, maxResultBytes);
        PolicyEngine policyEngine = new PolicyEngine() {
            @Override
            public PolicySnapshot acquireSnapshot() {
                return com.example.harness.security.SecurityTestSupport.snapshot(
                        "execute_readonly_sql", "sample_table_data",
                        "list_tables", "describe_table", "search_schema");
            }

            @Override
            public AuthorizationDecision authorizeDataSource(
                    com.example.harness.security.SecurityContext context,
                    PolicySnapshot snapshot) {
                return AuthorizationDecision.allow();
            }
        };
        return new DefaultSecurityGateway(
                policyEngine,
                (context, operation, snapshot) -> AuthorizationDecision.allow(),
                registry,
                validator,
                new MySqlQueryExecutor(registry, validator, mapper, objectMapper),
                TestAnalysisExecutors.empty(),
                new JdbcMetadataExecutor(registry, objectMapper, sensitiveFieldPolicy),
                event -> { },
                new PythonAnalysisProperties(),
                new ChartGenerationProperties());
    }
}
