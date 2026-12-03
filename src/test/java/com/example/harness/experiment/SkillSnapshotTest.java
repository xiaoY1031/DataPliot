package com.example.harness.experiment;

import com.example.harness.skill.SkillLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import static org.junit.jupiter.api.Assertions.*;

class SkillSnapshotTest {
    @Test
    void oneReadBindsBodyAndFileHashEvenAfterFileChanges(@TempDir Path root) throws Exception {
        Path folder = root.resolve("database-exploration"); Files.createDirectories(folder);
        Path file = folder.resolve("SKILL.md");
        byte[] original = "---\nname: database-exploration\ndescription: synthetic\n---\noriginal instructions\n".getBytes(StandardCharsets.UTF_8);
        Files.write(file, original);
        var provisioner = new SkillProvisioner(new SkillLoader(root.toString()), root);
        var first = provisioner.load("database-exploration", "PROGRESSIVE");
        Files.writeString(file, "---\nname: database-exploration\ndescription: synthetic\n---\nupdated instructions\n");
        assertEquals("original instructions", first.instructions());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(original)), first.fileSha256());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(first.instructions().getBytes(StandardCharsets.UTF_8))), first.instructionsSha256());
        var second = provisioner.load("database-exploration", "PROGRESSIVE");
        assertEquals("updated instructions", second.instructions());
        assertNotEquals(first.fileSha256(), second.fileSha256());
    }

    @Test
    void progressiveToolBodyMatchesRecordedHashAfterDiskChange(@TempDir Path root) throws Exception {
        Path folder = root.resolve("database-exploration"); Files.createDirectories(folder);
        Path file = folder.resolve("SKILL.md");
        Files.writeString(file, "---\nname: database-exploration\ndescription: synthetic\n---\nfirst body\n");
        var loader = new SkillLoader(root.toString());
        var defs = new java.util.ArrayList<com.example.harness.tool.AgentTool>();
        defs.add(new com.example.harness.skill.LoadSkillTool(loader));
        for (String name : AgentExecutionProfile.DATABASE_TOOLS) defs.add(new com.example.harness.tool.AgentTool() {
            public com.example.harness.tool.ToolDefinition definition() { return new com.example.harness.tool.ToolDefinition(name, "synthetic", java.util.Map.of("type", "object")); }
            public com.example.harness.tool.ToolResult execute(com.example.harness.tool.ToolInvocation i) { throw new AssertionError(); }
        });
        var registry = new com.example.harness.tool.ToolRegistry(defs);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var seen = new java.util.ArrayList<com.example.harness.llm.model.LlmRequest>();
        com.example.harness.llm.LlmClient model = request -> {
            seen.add(request);
            if (seen.size() == 1) return new com.example.harness.llm.model.LlmResponse(com.example.harness.llm.model.LlmMessage.assistant(null, java.util.List.of(new com.example.harness.llm.model.LlmToolCall("a", "function", "load_skill", "{\"name\":\"database-exploration\"}"))), "tool_calls");
            try { Files.writeString(file, "---\nname: database-exploration\ndescription: synthetic\n---\nsecond body\n"); } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
            return new com.example.harness.llm.model.LlmResponse(com.example.harness.llm.model.LlmMessage.assistant("done", java.util.List.of()), "stop");
        };
        var profile = AgentExecutionProfile.forGroup("B");
        var runtime = new ExperimentAgentRuntime(model, new ExperimentToolExecutor(new com.example.harness.tool.ToolExecutor(registry, mapper)), new ScopedToolSet(registry, profile), new SkillProvisioner(loader, root), mapper);
        var result = runtime.run(profile, "system", "question");
        String toolContent = seen.get(1).messages().stream().filter(m -> m.role() == com.example.harness.llm.model.LlmMessage.Role.TOOL).findFirst().orElseThrow().content();
        assertTrue(toolContent.endsWith("first body"));
        String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest("first body".getBytes(StandardCharsets.UTF_8)));
        assertEquals(expected, result.skills().get(0).instructionsSha256());
        assertEquals("second body", new SkillProvisioner(loader, root).load("database-exploration", "PROGRESSIVE").instructions());
    }
}
