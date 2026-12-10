package com.example.harness.tool;

import com.example.harness.agent.AgentLoop;
import com.example.harness.agent.AgentRuntime;
import com.example.harness.context.ContextManager;
import com.example.harness.llm.LlmClient;
import com.example.harness.security.PrincipalResolver;
import com.example.harness.security.SecurityContextFactory;
import com.example.harness.security.gateway.DefaultSecurityGateway;
import com.example.harness.security.gateway.MetadataExecutor;
import com.example.harness.security.gateway.QueryExecutor;
import com.example.harness.security.gateway.SecurityGateway;
import com.example.harness.skill.LoadSkillTool;
import com.example.harness.task.TaskStore;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolExecutorArchitectureAcceptanceTest {

    private static final List<Class<?>> CORE_EXECUTION_SLICE = List.of(
            ToolExecutor.class,
            ToolRegistry.class,
            SecurityContextFactory.class,
            SecurityGateway.class,
            DefaultSecurityGateway.class,
            ListTablesTool.class,
            DescribeTableTool.class,
            SearchSchemaTool.class,
            SampleTableDataTool.class,
            ExecuteReadonlySqlTool.class,
            LoadSkillTool.class);

    private static final Set<Class<?>> FORBIDDEN_DEMO_TYPES = Set.of(
            AgentLoop.class,
            AgentRuntime.class,
            TaskStore.class,
            LlmClient.class,
            ContextManager.class);

    @Test
    void toolExecutorAndCoreExecutionSliceDoNotDependOnDemoAgentRuntime() {
        for (Class<?> type : CORE_EXECUTION_SLICE) {
            Set<Class<?>> dependencies = declaredDependencies(type);
            for (Class<?> forbidden : FORBIDDEN_DEMO_TYPES) {
                assertFalse(dependencies.contains(forbidden),
                        () -> type.getName() + " must not depend on " + forbidden.getName());
            }
        }
    }

    @Test
    void databaseToolsDependOnSecurityGatewayNotJdbcExecutors() {
        for (Class<?> toolClass : List.of(
                ListTablesTool.class,
                DescribeTableTool.class,
                SearchSchemaTool.class,
                SampleTableDataTool.class,
                ExecuteReadonlySqlTool.class)) {
            Set<Class<?>> dependencies = declaredDependencies(toolClass);
            assertTrue(dependencies.contains(SecurityGateway.class),
                    () -> toolClass.getSimpleName() + " must depend on SecurityGateway");
            assertFalse(dependencies.contains(DataSource.class));
            assertFalse(dependencies.contains(QueryExecutor.class));
            assertFalse(dependencies.contains(MetadataExecutor.class));
            assertFalse(dependencies.stream().anyMatch(type ->
                    type.getSimpleName().startsWith("Jdbc")
                            || type.getName().contains("MySqlQueryExecutor")));
        }
    }

    @Test
    void demoAgentUsesToolExecutorAsItsToolExecutionBoundary() throws IOException {
        Set<Class<?>> agentDependencies = declaredDependencies(AgentLoop.class);
        assertTrue(agentDependencies.contains(ToolExecutor.class));
        assertFalse(agentDependencies.contains(AgentTool.class));
        for (Class<?> databaseTool : List.of(
                ListTablesTool.class,
                DescribeTableTool.class,
                SearchSchemaTool.class,
                SampleTableDataTool.class,
                ExecuteReadonlySqlTool.class,
                LoadSkillTool.class)) {
            assertFalse(agentDependencies.contains(databaseTool));
        }

        Path mainJava = Path.of("src", "main", "java");
        List<Path> bypassCallSites = new ArrayList<>();
        try (Stream<Path> files = Files.walk(mainJava)) {
            files.filter(path -> path.toString().endsWith(".java"))
                    .filter(path -> !path.endsWith(Path.of(
                            "com", "example", "harness", "tool", "ToolExecutor.java")))
                    .forEach(path -> {
                        try {
                            String source = Files.readString(path);
                            if (source.contains("tool.execute(context, invocation)")) {
                                bypassCallSites.add(path);
                            }
                        } catch (IOException e) {
                            throw new IllegalStateException(e);
                        }
                    });
        }
        assertTrue(bypassCallSites.isEmpty(),
                () -> "ToolExecutor 之外发现 AgentTool 执行调用：" + bypassCallSites);
    }

    @Test
    void futureMcpAdapterMayOnlyImportTheApprovedCoreFacade() throws IOException {
        Path mcpRoot = Path.of("src", "main", "java", "com", "example", "harness", "mcp");
        if (!Files.exists(mcpRoot)) {
            assertFalse(Files.exists(mcpRoot), "Batch 1 不应新增 MCP Adapter");
            return;
        }

        Set<String> allowedCoreImports = Set.of(
                ToolRegistry.class.getName(),
                ToolExecutor.class.getName(),
                PrincipalResolver.class.getName(),
                SecurityContextFactory.class.getName());
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(mcpRoot)) {
            files.filter(path -> path.toString().endsWith(".java"))
                    .forEach(path -> {
                        try {
                            for (String line : Files.readAllLines(path)) {
                                String trimmed = line.trim();
                                if (trimmed.startsWith("import com.example.harness.")) {
                                    String imported = trimmed
                                            .substring("import ".length(), trimmed.length() - 1);
                                    if (!allowedCoreImports.contains(imported)) {
                                        violations.add(path + " -> " + imported);
                                    }
                                }
                            }
                        } catch (IOException e) {
                            throw new IllegalStateException(e);
                        }
                    });
        }
        assertTrue(violations.isEmpty(),
                () -> "MCP Adapter 只能依赖批准的 Core 门面：" + violations);
    }

    private Set<Class<?>> declaredDependencies(Class<?> type) {
        Stream<Class<?>> fieldTypes = Stream.of(type.getDeclaredFields())
                .map(Field::getType);
        Stream<Class<?>> constructorTypes = Stream.of(type.getDeclaredConstructors())
                .flatMap((Constructor<?> constructor) ->
                        Stream.of(constructor.getParameterTypes()));
        return Stream.concat(fieldTypes, constructorTypes)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }
}
