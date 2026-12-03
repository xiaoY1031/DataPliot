package com.example.harness.experiment;

import com.example.harness.skill.SkillLoader;
import com.example.harness.tool.ToolExecutor;
import com.example.harness.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import javax.sql.DataSource;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.verifyNoInteractions;

@SpringBootTest
class ProductionSchemaIntegrationTest {
    @MockitoBean DataSource dataSource;
    @Autowired ToolRegistry registry;
    @Autowired ToolExecutor executor;
    @Autowired ObjectMapper mapper;
    @Autowired SkillLoader loader;

    @Test
    void actualSpringBeansMatchExperimentSchemasAndGate() {
        var source = ExperimentCli.productionDefinitions(mapper, loader);
        for (var expected : source.listDefinitions()) assertEquals(expected, registry.find(expected.name()).orElseThrow().definition());
        var b = new ScopedToolSet(registry, AgentExecutionProfile.forGroup("B"));
        var c = new ScopedToolSet(registry, AgentExecutionProfile.forGroup("C"));
        assertEquals(b.definitions(b.snapshot(Set.of())), c.definitions(c.snapshot(Set.of("database-exploration"))));
        var d = new ScopedToolSet(registry, AgentExecutionProfile.forGroup("D"));
        var scopedExecutor = new ExperimentToolExecutor(executor);
        for (String name : AgentExecutionProfile.DATABASE_TOOLS) {
            assertFalse(d.snapshot(Set.of()).contains(name));
            assertTrue(d.snapshot(Set.of("database-exploration")).contains(name));
            assertEquals("TOOL_NOT_AUTHORIZED", scopedExecutor.execute(d.snapshot(Set.of()), "id", name, "{}").errorCode());
        }
        verifyNoInteractions(dataSource);
    }
}
