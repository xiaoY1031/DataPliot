package com.example.harness.experiment;

import com.example.harness.tool.ToolExecutor;
import com.example.harness.tool.ToolResult;
import java.util.Set;

/** Checks the request-time authorization snapshot before entering the production executor. */
public final class ExperimentToolExecutor {
    private final ToolExecutor delegate;

    public ExperimentToolExecutor(ToolExecutor delegate) { this.delegate = delegate; }

    public ToolResult execute(Set<String> requestPermissions, String id, String name, String arguments) {
        if (!requestPermissions.contains(name)) {
            return ToolResult.failure("TOOL_NOT_AUTHORIZED", "Tool is not authorized for this request");
        }
        return delegate.execute(id, name, arguments);
    }

    public SkillExecution executeSkill(Set<String> permissions, String arguments, SkillProvisioner skills, com.fasterxml.jackson.databind.ObjectMapper mapper) {
        if (!permissions.contains("load_skill")) return new SkillExecution(ToolResult.failure("TOOL_NOT_AUTHORIZED", "Tool is not authorized for this request"), null);
        try {
            var args = mapper.readTree(arguments);
            if (args == null || !args.isObject() || args.size() != 1 || !args.path("name").isTextual() || args.path("name").asText().isBlank())
                return new SkillExecution(ToolResult.failure("INVALID_ARGUMENTS", "Skill name is required"), null);
            var skill = skills.load(args.path("name").asText(), "PROGRESSIVE");
            return new SkillExecution(ToolResult.success("已加载 Skill：" + skill.name() + "\n\n" + skill.instructions()), skill);
        } catch (com.example.harness.skill.SkillLoader.SkillNotFoundException e) {
            return new SkillExecution(ToolResult.failure("UNKNOWN_SKILL", e.getMessage()), null);
        } catch (java.io.IOException | IllegalArgumentException e) {
            return new SkillExecution(ToolResult.failure("INVALID_ARGUMENTS", "Invalid Skill arguments"), null);
        }
    }
    public record SkillExecution(ToolResult result, SkillProvisioner.ProvisionedSkill skill) { }
}
