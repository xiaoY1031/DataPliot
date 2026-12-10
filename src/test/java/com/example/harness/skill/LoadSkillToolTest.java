package com.example.harness.skill;

import com.example.harness.security.SecurityContext;
import com.example.harness.security.SecurityTestSupport;
import com.example.harness.tool.ToolInvocation;
import com.example.harness.tool.ToolExecutor;
import com.example.harness.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.example.harness.security.SecurityTestSupport.execute;
import static com.example.harness.security.SecurityTestSupport.executor;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class LoadSkillToolTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void loadsOneSkillThroughTheExistingToolRegistryAndExecutor() throws IOException {
        SkillLoader loader = loaderWithSkill();
        LoadSkillTool loadSkillTool = new LoadSkillTool(loader);
        ToolRegistry registry = new ToolRegistry(List.of(loadSkillTool));
        ToolExecutor executor = executor(registry, new ObjectMapper());

        var result = execute(executor, "call-1", "load_skill", "{\"name\":\"data-analysis\"}");

        assertTrue(result.success());
        assertTrue(result.content().contains("ANALYSIS_RULES"));
        assertFalse(result.content().contains("name: data-analysis"));
        assertEquals("已加载 Skill：data-analysis\n\n# ANALYSIS_RULES\n"
                + "Use evidence and do not invent results.", result.content());
        assertEquals("load_skill", registry.listDefinitions().get(0).name());
    }

    @Test
    void directCallsWithoutSecurityContextFailClosedBeforeSkillLoader() throws Exception {
        SkillLoader loader = mock(SkillLoader.class);
        LoadSkillTool tool = new LoadSkillTool(loader);
        ToolInvocation invocation = new ToolInvocation(
                "direct-load-skill",
                "load_skill",
                new ObjectMapper().readTree("{\"name\":\"data-analysis\"}"));

        var directResult = tool.execute(invocation);
        var explicitNullContextResult = tool.execute((SecurityContext) null, invocation);

        assertFalse(directResult.success());
        assertEquals("SECURITY_CONTEXT_REQUIRED", directResult.errorCode());
        assertFalse(explicitNullContextResult.success());
        assertEquals("SECURITY_CONTEXT_REQUIRED", explicitNullContextResult.errorCode());
        verifyNoInteractions(loader);
    }

    @Test
    void unauthorizedPrincipalIsRejectedBeforeSkillLoader() {
        SkillLoader loader = mock(SkillLoader.class);
        ToolExecutor executor = executor(
                new ToolRegistry(List.of(new LoadSkillTool(loader))),
                new ObjectMapper());
        SecurityContext context = new SecurityContext(
                SecurityTestSupport.principal("batch-1-unauthorized"),
                "load_skill",
                "default",
                "batch-1-load-skill-denied",
                "request-load-skill-denied");

        var result = executor.execute(
                context,
                "call-load-skill-denied",
                "load_skill",
                "{\"name\":\"data-analysis\"}");

        assertFalse(result.success());
        assertEquals("SECURITY_PRINCIPAL_UNKNOWN", result.errorCode());
        verifyNoInteractions(loader);
    }

    @Test
    void toolEntryAuditFailurePreventsSkillLoading() {
        SkillLoader loader = mock(SkillLoader.class);
        ToolExecutor executor = SecurityTestSupport.executor(
                new ToolRegistry(List.of(new LoadSkillTool(loader))),
                new ObjectMapper(),
                null,
                event -> {
                    throw new IllegalStateException("simulated audit failure");
                });

        var result = executor.execute(
                SecurityTestSupport.context("load_skill"),
                "call-load-skill-audit-failure",
                "load_skill",
                "{\"name\":\"data-analysis\"}");

        assertFalse(result.success());
        assertEquals("SECURITY_AUDIT_UNAVAILABLE", result.errorCode());
        verifyNoInteractions(loader);
    }

    @Test
    void returnsExplicitErrorsForUnknownAndInvalidSkillNames() throws IOException {
        ToolExecutor executor = executor(
                new ToolRegistry(List.of(new LoadSkillTool(loaderWithSkill()))),
                new ObjectMapper());

        var unknown = execute(executor, "call-1", "load_skill", "{\"name\":\"missing-skill\"}");
        var invalid = execute(executor, "call-2", "load_skill", "{\"name\":\"../outside\"}");
        var missingName = execute(executor, "call-3", "load_skill", "{}");

        assertFalse(unknown.success());
        assertEquals("UNKNOWN_SKILL", unknown.errorCode());
        assertTrue(unknown.content().contains("Skill 不存在：missing-skill"));
        assertFalse(invalid.success());
        assertEquals("INVALID_ARGUMENTS", invalid.errorCode());
        assertFalse(missingName.success());
        assertEquals("INVALID_ARGUMENTS", missingName.errorCode());
    }

    private SkillLoader loaderWithSkill() throws IOException {
        Path root = Files.createDirectory(temporaryDirectory.resolve("skills-" + System.nanoTime()));
        Path skillDirectory = Files.createDirectory(root.resolve("data-analysis"));
        Files.writeString(skillDirectory.resolve("SKILL.md"), """
                ---
                name: data-analysis
                description: Analyze supplied data.
                ---
                # ANALYSIS_RULES
                Use evidence and do not invent results.
                """);
        return new SkillLoader(root.toString());
    }
}
