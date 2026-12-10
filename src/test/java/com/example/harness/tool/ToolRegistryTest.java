package com.example.harness.tool;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ToolRegistryTest {

    @Test
    void registersFindsAndListsTools() {
        AgentTool tool = tool("list_tables");
        ToolRegistry registry = new ToolRegistry(List.of());

        registry.register(tool);

        assertSame(tool, registry.find("list_tables").orElseThrow());
        assertEquals(List.of(tool), registry.listTools());
        assertEquals(List.of(tool.definition()), registry.listDefinitions());
    }

    @Test
    void rejectsDuplicateToolNames() {
        ToolRegistry registry = new ToolRegistry(List.of(tool("list_tables")));

        var error = assertThrows(IllegalStateException.class,
                () -> registry.register(tool("list_tables")));

        assertEquals("重复的工具名称：list_tables", error.getMessage());
    }

    @Test
    void listsDefinitionsExcludingTaskScopedTools() {
        AgentTool loadSkill = mock(AgentTool.class);
        AgentTool databaseTool = mock(AgentTool.class);
        ToolDefinition loadSkillDefinition = new ToolDefinition(
                "load_skill", "加载 Skill", Map.of("type", "object"));
        ToolDefinition databaseDefinition = new ToolDefinition(
                "list_tables", "列出表", Map.of("type", "object"));
        when(loadSkill.definition()).thenReturn(loadSkillDefinition);
        when(databaseTool.definition()).thenReturn(databaseDefinition);
        ToolRegistry registry = new ToolRegistry(List.of(loadSkill, databaseTool));

        assertEquals(
                List.of(databaseDefinition),
                registry.listDefinitionsExcluding(Set.of("load_skill")));
    }

    private AgentTool tool(String name) {
        AgentTool tool = mock(AgentTool.class);
        when(tool.definition()).thenReturn(new ToolDefinition(
                name, "test", Map.of("type", "object")));
        return tool;
    }
}
