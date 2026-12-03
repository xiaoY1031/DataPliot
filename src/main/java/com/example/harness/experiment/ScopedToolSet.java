package com.example.harness.experiment;

import com.example.harness.tool.ToolDefinition;
import com.example.harness.tool.ToolRegistry;
import java.util.List;
import java.util.Set;
import java.util.HashSet;

/** A fresh immutable authorization snapshot is created at every model request. */
public final class ScopedToolSet {
    private final ToolRegistry registry;
    private final AgentExecutionProfile profile;

    public ScopedToolSet(ToolRegistry registry, AgentExecutionProfile profile) {
        this.registry = registry;
        this.profile = profile;
        for (String name : profile.baseTools()) {
            if (registry.find(name).isEmpty()) throw new IllegalStateException("Missing base tool: " + name);
        }
        if (profile.skillMode() != SkillProvisionMode.NONE && registry.find("load_skill").isEmpty()) {
            throw new IllegalStateException("Missing load_skill tool");
        }
    }

    public Set<String> snapshot(Set<String> loadedSkills) {
        Set<String> allowed = new HashSet<>();
        if (profile.toolPolicy() == ToolAccessPolicy.ALWAYS_OPEN || loadedSkills.contains(profile.targetSkill())) {
            allowed.addAll(profile.baseTools());
        }
        if (profile.skillMode() != SkillProvisionMode.NONE) allowed.add("load_skill");
        return Set.copyOf(allowed);
    }

    public List<ToolDefinition> definitions(Set<String> snapshot) {
        return registry.listDefinitions().stream().filter(d -> snapshot.contains(d.name())).toList();
    }
}
