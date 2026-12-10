package com.example.harness.tool;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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

    private AgentTool tool(String name) {
        AgentTool tool = mock(AgentTool.class);
        when(tool.definition()).thenReturn(new ToolDefinition(
                name, "test", Map.of("type", "object")));
        return tool;
    }
}
