package com.example.harness.tool;

import com.example.harness.security.SecurityContext;
import com.example.harness.security.SecurityTestSupport;
import com.example.harness.security.gateway.GatewayResult;
import com.example.harness.security.gateway.AnalysisDataset;
import com.example.harness.security.gateway.AnalysisQueryRequest;
import com.example.harness.security.gateway.MetadataRequest;
import com.example.harness.security.gateway.MetadataResult;
import com.example.harness.security.gateway.SecurityGateway;
import com.example.harness.security.gateway.SqlQueryRequest;
import com.example.harness.security.gateway.TabularResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabaseToolGatewayArchitectureTest {

    private static final List<Class<?>> MIGRATED_TOOLS = List.of(
            ListTablesTool.class,
            DescribeTableTool.class,
            SearchSchemaTool.class,
            SampleTableDataTool.class);

    private static final List<Class<?>> ALL_DATABASE_TOOLS = List.of(
            ListTablesTool.class,
            DescribeTableTool.class,
            SearchSchemaTool.class,
            SampleTableDataTool.class,
            ExecuteReadonlySqlTool.class,
            RunPythonAnalysisTool.class,
            GenerateChartTool.class);

    @Test
    void migratedToolsHoldOnlySecurityGatewayAsRuntimeDependency() {
        Set<Class<?>> forbidden = Set.of(
                DataSource.class,
                Connection.class,
                DatabaseMetaData.class,
                ReadonlySqlValidator.class);

        for (Class<?> toolClass : MIGRATED_TOOLS) {
            List<Field> runtimeFields = java.util.Arrays.stream(toolClass.getDeclaredFields())
                    .filter(field -> !java.lang.reflect.Modifier.isStatic(field.getModifiers()))
                    .toList();
            assertEquals(1, runtimeFields.size(), toolClass.getSimpleName());
            assertEquals(SecurityGateway.class, runtimeFields.get(0).getType());
            assertTrue(java.util.Arrays.stream(toolClass.getDeclaredConstructors())
                    .allMatch(constructor -> java.util.Arrays.equals(
                            constructor.getParameterTypes(),
                            new Class<?>[]{SecurityGateway.class})));
            assertFalse(runtimeFields.stream().anyMatch(field -> forbidden.contains(field.getType())));
        }
    }

    @Test
    void noDatabaseToolCanInjectJdbcOrLegacyQueryExecutor() {
        for (Class<?> toolClass : ALL_DATABASE_TOOLS) {
            List<Class<?>> dependencyTypes = java.util.Arrays.stream(
                            toolClass.getDeclaredConstructors())
                    .flatMap(constructor -> java.util.Arrays.stream(
                            constructor.getParameterTypes()))
                    .toList();
            assertFalse(dependencyTypes.stream().anyMatch(type ->
                            type == DataSource.class
                                    || type == Connection.class
                                    || type == DatabaseMetaData.class
                                    || type == ReadonlySqlValidator.class
                                    || type.getSimpleName().equals("ReadonlyQueryExecutor")),
                    toolClass.getSimpleName());
        }

        assertTrue(java.util.Arrays.stream(RunPythonAnalysisTool.class.getDeclaredFields())
                .anyMatch(field -> field.getType() == SecurityGateway.class));
        assertTrue(java.util.Arrays.stream(GenerateChartTool.class.getDeclaredFields())
                .anyMatch(field -> field.getType() == SecurityGateway.class));
    }

    @Test
    void toolsFailClosedWithoutTrustedContext() {
        SecurityGateway gateway = new RecordingGateway();
        ObjectMapper objectMapper = new ObjectMapper();

        assertEquals("SECURITY_CONTEXT_REQUIRED", new ListTablesTool(gateway)
                .execute(new ToolInvocation("1", "list_tables", objectMapper.createObjectNode()))
                .errorCode());
        assertEquals("SECURITY_CONTEXT_REQUIRED", new DescribeTableTool(gateway)
                .execute(new ToolInvocation("2", "describe_table", objectMapper.createObjectNode()))
                .errorCode());
        assertEquals("SECURITY_CONTEXT_REQUIRED", new SearchSchemaTool(gateway)
                .execute(new ToolInvocation("3", "search_schema", objectMapper.createObjectNode()))
                .errorCode());
        assertEquals("SECURITY_CONTEXT_REQUIRED", new SampleTableDataTool(gateway)
                .execute(new ToolInvocation("4", "sample_table_data", objectMapper.createObjectNode()))
                .errorCode());
    }

    @Test
    void toolsSendTypedRequestsToTheSingleGateway() {
        RecordingGateway gateway = new RecordingGateway();
        ObjectMapper objectMapper = new ObjectMapper();

        new ListTablesTool(gateway).execute(
                SecurityTestSupport.context("list_tables"),
                new ToolInvocation("1", "list_tables", objectMapper.createObjectNode()));
        assertEquals(MetadataRequest.Type.LIST_TABLES, gateway.metadataRequest.get().type());

        var describeArguments = objectMapper.createObjectNode().put("table_name", "post");
        new DescribeTableTool(gateway).execute(
                SecurityTestSupport.context("describe_table"),
                new ToolInvocation("2", "describe_table", describeArguments));
        assertEquals(MetadataRequest.Type.DESCRIBE_TABLE, gateway.metadataRequest.get().type());
        assertEquals("post", gateway.metadataRequest.get().tableName());

        var searchArguments = objectMapper.createObjectNode();
        searchArguments.putArray("keywords").add("shop");
        new SearchSchemaTool(gateway).execute(
                SecurityTestSupport.context("search_schema"),
                new ToolInvocation("3", "search_schema", searchArguments));
        assertEquals(MetadataRequest.Type.SEARCH_SCHEMA, gateway.metadataRequest.get().type());
        assertEquals(List.of("shop"), gateway.metadataRequest.get().keywords());

        var sampleArguments = objectMapper.createObjectNode()
                .put("table_name", "post")
                .put("limit", 4);
        new SampleTableDataTool(gateway).execute(
                SecurityTestSupport.context("sample_table_data"),
                new ToolInvocation("4", "sample_table_data", sampleArguments));
        assertEquals("post", gateway.sqlRequest.get().tableName());
        assertEquals(4, gateway.sqlRequest.get().sampleLimit());
    }

    private static final class RecordingGateway implements SecurityGateway {
        private final AtomicReference<MetadataRequest> metadataRequest = new AtomicReference<>();
        private final AtomicReference<SqlQueryRequest> sqlRequest = new AtomicReference<>();

        @Override
        public GatewayResult<TabularResult> executeSql(
                SecurityContext context,
                SqlQueryRequest request) {
            sqlRequest.set(request);
            return GatewayResult.success(new TabularResult("{}"));
        }

        @Override
        public GatewayResult<AnalysisDataset> executeAnalysisSql(
                SecurityContext context,
                AnalysisQueryRequest request) {
            return GatewayResult.success(new AnalysisDataset(
                    "{\"columns\":[],\"rows\":[],\"rowCount\":0}"
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    0,
                    0));
        }

        @Override
        public GatewayResult<MetadataResult> readMetadata(
                SecurityContext context,
                MetadataRequest request) {
            metadataRequest.set(request);
            return GatewayResult.success(new MetadataResult("{}"));
        }
    }
}
