package com.example.harness.experiment;

import com.example.harness.llm.model.LlmMessage;
import com.example.harness.skill.LoadedSkill;
import com.example.harness.skill.SkillLoader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

public final class SkillProvisioner {
    private final SkillLoader loader;
    private final Path root;

    public SkillProvisioner(SkillLoader loader, Path root) {
        this.loader = loader;
        this.root = root.toAbsolutePath().normalize();
    }

    public String catalog() {
        var metadata = loader.listMetadata();
        if (metadata.isEmpty()) return null;
        StringBuilder result = new StringBuilder("可用 Skills（以下仅包含名称和描述；需要完整工作指令时调用 load_skill）：\n");
        metadata.forEach(s -> result.append("- ").append(s.name()).append("：").append(s.description()).append('\n'));
        return result.append("只加载当前任务需要的 Skill。调用前先检查对话历史；若其中已包含该 Skill 的完整指令，不要重复加载。"
                + "Skill 只提供工作方法，不代表当前已具备相应执行工具；缺少工具时必须说明限制，不得伪造执行结果。").toString();
    }

    public ProvisionedSkill load(String name, String source) {
        Instant at = Instant.now();
        var snapshot = loader.loadSnapshot(name);
        LoadedSkill skill = snapshot.skill();
        return new ProvisionedSkill(name, source, at.toString(), snapshot.fileSha256(),
                hash(skill.instructions().getBytes(StandardCharsets.UTF_8)), skill.instructions());
    }

    public List<LlmMessage> initialMessages(AgentExecutionProfile profile, String systemPrompt, String userMessage,
            List<ProvisionedSkill> skills) {
        List<LlmMessage> messages = new ArrayList<>();
        messages.add(LlmMessage.system(systemPrompt));
        if (profile.skillMode() != SkillProvisionMode.NONE) {
            String catalog = catalog();
            if (catalog != null) messages.add(LlmMessage.system(catalog));
        }
        if (profile.skillMode() == SkillProvisionMode.PRELOADED) {
            ProvisionedSkill skill = load(profile.targetSkill(), "PRELOADED");
            skills.add(skill);
            messages.add(LlmMessage.system("已加载 Skill：" + skill.name() + "\n\n" + skill.instructions()));
        }
        messages.add(LlmMessage.system("当前任务目标：" + userMessage));
        messages.add(LlmMessage.user(userMessage));
        return messages;
    }

    private static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    public record ProvisionedSkill(String name, String source, String loadedAt, String fileSha256,
            String instructionsSha256, String instructions) { }
}
