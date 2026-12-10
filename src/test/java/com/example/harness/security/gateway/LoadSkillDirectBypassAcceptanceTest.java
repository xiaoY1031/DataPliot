package com.example.harness.security.gateway;

import com.example.harness.skill.LoadSkillTool;
import com.example.harness.skill.SkillLoader;
import com.example.harness.tool.ToolInvocation;
import com.example.harness.tool.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Batch 1 安全验收：直接拿到 load_skill Bean 时也必须失败关闭，
 * 只有 ToolExecutor 能在入口授权和审计后执行它。
 */
class LoadSkillDirectBypassAcceptanceTest {

    @Test
    void loadSkillBeanCannotBypassToolExecutorAuthorizationAndAudit() throws Exception {
        LoadSkillTool tool = new LoadSkillTool(new SkillLoader("skills"));
        ToolResult result = tool.execute(new ToolInvocation(
                "direct-load-skill",
                "load_skill",
                new ObjectMapper().readTree("{\"name\":\"data-analysis\"}")));

        assertFalse(result.success(),
                "直接调用 load_skill Bean 绕过了 ToolExecutor 的入口授权、审计和 Trace");
        assertEquals("SECURITY_CONTEXT_REQUIRED", result.errorCode());
    }
}
