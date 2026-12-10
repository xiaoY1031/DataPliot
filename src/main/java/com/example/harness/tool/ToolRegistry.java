package com.example.harness.tool;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class ToolRegistry {

    private final Map<String, AgentTool> tools = new ConcurrentHashMap<>();

    /** Spring 在应用启动时注入并注册全部 AgentTool Bean。 */
    public ToolRegistry(List<AgentTool> agentTools) {
        agentTools.forEach(this::register);
    }

    public void register(AgentTool tool) {
        if (tool == null) {
            throw new IllegalArgumentException("不能注册空工具");
        }
        ToolDefinition definition = tool.definition();
        if (definition == null) {
            throw new IllegalArgumentException("工具定义不能为空：" + tool.getClass().getName());
        }

        AgentTool existing = tools.putIfAbsent(definition.name(), tool);
        if (existing != null) {
            throw new IllegalStateException("重复的工具名称：" + definition.name());
        }
    }

    public Optional<AgentTool> find(String name) {
        return name == null ? Optional.empty() : Optional.ofNullable(tools.get(name));
    }

    public List<AgentTool> listTools() {
        return tools.values().stream()
                .sorted((left, right) -> left.definition().name()
                        .compareTo(right.definition().name()))
                .toList();
    }

    public List<ToolDefinition> listDefinitions() {
        return listTools().stream()
                .map(AgentTool::definition)
                .toList();
    }

    public List<ToolDefinition> listDefinitionsExcluding(Set<String> excludedNames) {
        Set<String> excluded = excludedNames == null ? Set.of() : Set.copyOf(excludedNames);
        return listTools().stream()
                .map(AgentTool::definition)
                .filter(definition -> !excluded.contains(definition.name()))
                .toList();
    }
}

