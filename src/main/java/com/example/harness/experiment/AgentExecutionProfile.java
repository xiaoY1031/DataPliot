package com.example.harness.experiment;

import java.util.Set;

/** Immutable experiment policy; mutable loaded-skill state belongs to a trial. */
public record AgentExecutionProfile(String group, SkillProvisionMode skillMode,
        ToolAccessPolicy toolPolicy, Set<String> baseTools, String targetSkill) {
    public static final Set<String> DATABASE_TOOLS = Set.of("list_tables", "describe_table",
            "search_schema", "sample_table_data", "execute_readonly_sql");

    public AgentExecutionProfile {
        baseTools = Set.copyOf(baseTools);
        if (group == null || skillMode == null || toolPolicy == null || targetSkill == null) {
            throw new IllegalArgumentException("Experiment profile fields are required");
        }
    }

    public static AgentExecutionProfile forGroup(String group) {
        return switch (group) {
            case "A" -> new AgentExecutionProfile(group, SkillProvisionMode.NONE, ToolAccessPolicy.ALWAYS_OPEN, DATABASE_TOOLS, "database-exploration");
            case "B" -> new AgentExecutionProfile(group, SkillProvisionMode.PROGRESSIVE_DISCLOSURE, ToolAccessPolicy.ALWAYS_OPEN, DATABASE_TOOLS, "database-exploration");
            case "C" -> new AgentExecutionProfile(group, SkillProvisionMode.PRELOADED, ToolAccessPolicy.ALWAYS_OPEN, DATABASE_TOOLS, "database-exploration");
            case "D" -> new AgentExecutionProfile(group, SkillProvisionMode.PROGRESSIVE_DISCLOSURE, ToolAccessPolicy.SKILL_GATED, DATABASE_TOOLS, "database-exploration");
            default -> throw new IllegalArgumentException("Unknown experiment group: " + group);
        };
    }
}
