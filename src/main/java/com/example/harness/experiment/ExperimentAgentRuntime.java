package com.example.harness.experiment;

import com.example.harness.llm.LlmClient;
import com.example.harness.llm.model.LlmMessage;
import com.example.harness.llm.model.LlmRequest;
import com.example.harness.llm.model.LlmResponse;
import com.example.harness.tool.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** An isolated loop. No production task history or global registry state is mutated. */
public final class ExperimentAgentRuntime {
    private final LlmClient client;
    private final ExperimentToolExecutor executor;
    private final ScopedToolSet tools;
    private final SkillProvisioner skills;
    private final ObjectMapper mapper;
    private final ExperimentResultStore store;

    public ExperimentAgentRuntime(LlmClient client, ExperimentToolExecutor executor, ScopedToolSet tools,
            SkillProvisioner skills, ObjectMapper mapper) {
        this(client, executor, tools, skills, mapper, null);
    }

    public ExperimentAgentRuntime(LlmClient client, ExperimentToolExecutor executor, ScopedToolSet tools,
            SkillProvisioner skills, ObjectMapper mapper, ExperimentResultStore store) {
        this.client = client; this.executor = executor; this.tools = tools; this.skills = skills; this.mapper = mapper; this.store = store;
    }

    public Result run(AgentExecutionProfile profile, String systemPrompt, String userMessage) {
        return run("unassigned", profile, systemPrompt, userMessage);
    }

    public Result run(String trialId, AgentExecutionProfile profile, String systemPrompt, String userMessage) {
        return run(trialId, profile, systemPrompt, userMessage, false);
    }

    public Result run(String trialId, AgentExecutionProfile profile, String systemPrompt, String userMessage, boolean requiresDatabase) {
        return run(trialId, profile, systemPrompt, userMessage, requiresDatabase, true);
    }

    public Result run(String trialId, AgentExecutionProfile profile, String systemPrompt, String userMessage, boolean requiresDatabase, boolean capabilityProtocol) {
        List<SkillProvisioner.ProvisionedSkill> loaded = new ArrayList<>();
        List<LlmMessage> history = skills.initialMessages(profile, systemPrompt, userMessage, loaded);
        Set<String> loadedNames = new HashSet<>();
        loaded.forEach(s -> loadedNames.add(s.name()));
        List<ToolEvent> events = new ArrayList<>();
        List<SqlEvidence> sqlEvidence = new ArrayList<>();
        List<LlmResponse> responses = new ArrayList<>();
        List<SkillEvent> skillEvents = new ArrayList<>();
        if (profile.skillMode() != SkillProvisionMode.NONE) emit(skillEvents, new SkillEvent(trialId, profile.targetSkill(), "CATALOG_AVAILABLE", profile.skillMode().name(), false, false, null, java.time.Instant.now().toString(), 0));
        for (var skill : loaded) emit(skillEvents, new SkillEvent(trialId, skill.name(), "PRELOADED", profile.skillMode().name(), false, true, skill.instructionsSha256(), skill.loadedAt(), 0));
        Set<String> previousPermissions = null;
        int capabilityVersion = 1;
        Set<String> newlyEnabled = Set.of();
        Set<String> sentTools = Set.of();
        boolean updatedRequestSent = false, acknowledged = false, correctionTriggered = false, falseNoToolsClaim = false;
        for (int round = 1; round <= 15; round++) {
            Set<String> currentPermissions = tools.snapshot(loadedNames);
            // A newly loaded Skill must be visible at least once, even on the last round.
            boolean pendingUpdate = previousPermissions != null && !previousPermissions.equals(currentPermissions);
            Set<String> permissions = round == 15 && !pendingUpdate ? Set.of() : currentPermissions;
            if (pendingUpdate) {
                var added = new HashSet<>(permissions);
                added.removeAll(previousPermissions);
                capabilityVersion++;
                newlyEnabled = Set.copyOf(added);
                if (capabilityProtocol && profile.toolPolicy() == ToolAccessPolicy.SKILL_GATED) {
                    try {
                        String notification = mapper.writeValueAsString(java.util.Map.of("event", "tool_capabilities_updated", "capability_version", capabilityVersion,
                                "newly_available_tools", added.stream().sorted().toList(), "available_tools", permissions.stream().sorted().toList()));
                        history.add(LlmMessage.system("本轮可用工具列表已更新：" + notification + "。请根据本次请求的工具定义完成任务。"));
                    } catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
                }
            }
            previousPermissions = permissions;
            var definitions = tools.definitions(permissions);
            if (store != null) {
                var audit = new java.util.LinkedHashMap<String, Object>();
                audit.put("requestId", trialId + "-" + round); audit.put("trialId", trialId); audit.put("round", round);
                audit.put("state", "CONSTRUCTED"); audit.put("capabilityVersion", capabilityVersion);
                audit.put("toolDefinitions", definitions); audit.put("loadedSkills", loadedNames.stream().sorted().toList());
                audit.put("capabilityNotificationAdded", pendingUpdate && capabilityProtocol && profile.toolPolicy() == ToolAccessPolicy.SKILL_GATED);
                audit.put("correctionTriggered", correctionTriggered);
                try { store.writeSensitiveChecked(store.directory().resolve("snapshots").resolve(trialId).resolve("request-" + round + "-constructed.json"), mapper.writeValueAsBytes(audit)); }
                catch (java.io.IOException e) { throw new java.io.UncheckedIOException("Cannot persist request audit", e); }
            }
            LlmResponse response = client.complete(new LlmRequest(history, definitions));
            sentTools = definitions.stream().map(d -> d.name()).collect(java.util.stream.Collectors.toUnmodifiableSet());
            if (capabilityVersion > 1 && sentTools.containsAll(newlyEnabled)) updatedRequestSent = true;
            for (var skill : loaded) emit(skillEvents, new SkillEvent(trialId, skill.name(), "DISCLOSED_IN_REQUEST", profile.skillMode().name(), false, true, skill.instructionsSha256(), java.time.Instant.now().toString(), round));
            responses.add(response);
            LlmMessage assistant = response.assistantMessage();
            if (assistant.toolCalls().isEmpty()) {
                if (assistant.content() == null || assistant.content().isBlank()) throw new IllegalStateException("Empty final answer");
                history.add(assistant);
                boolean attempted = events.stream().anyMatch(e -> AgentExecutionProfile.DATABASE_TOOLS.contains(e.name()));
                if (requiresDatabase && sentTools.containsAll(AgentExecutionProfile.DATABASE_TOOLS) && !attempted && claimsNoTools(assistant.content())) falseNoToolsClaim = true;
                if (capabilityProtocol && !correctionTriggered && requiresDatabase && profile.toolPolicy() == ToolAccessPolicy.SKILL_GATED
                        && loadedNames.contains("database-exploration") && sentTools.containsAll(AgentExecutionProfile.DATABASE_TOOLS)
                        && !attempted && claimsNoTools(assistant.content()) && round < 14) {
                    correctionTriggered = true;
                    history.add(LlmMessage.system("服务端能力状态：本次请求已提供数据库工具，请使用当前工具查询并依据结果回答。"));
                    continue;
                }
                boolean succeeded = events.stream().anyMatch(e -> AgentExecutionProfile.DATABASE_TOOLS.contains(e.name()) && e.success());
                boolean sql = events.stream().anyMatch(e -> "execute_readonly_sql".equals(e.name()) && e.success());
                boolean rejected = events.stream().anyMatch(e -> AgentExecutionProfile.DATABASE_TOOLS.contains(e.name()) && "TOOL_NOT_AUTHORIZED".equals(e.errorCode()));
                boolean executionFailed = events.stream().anyMatch(e -> AgentExecutionProfile.DATABASE_TOOLS.contains(e.name()) && !e.success() && !"TOOL_NOT_AUTHORIZED".equals(e.errorCode()));
                String failure = requiresDatabase && !sql ? (rejected ? "TOOL_EXECUTION_REJECTED" : executionFailed ? "DATABASE_TOOL_EXECUTION_FAILED" : attempted ? "DATABASE_TOOL_CALLED_WITHOUT_SQL" : events.isEmpty() ? "NO_TOOL_CALLED" : !updatedRequestSent ? "CAPABILITY_UPDATE_NOT_CONSUMED" : "OTHER_TOOL_CALLED_WITHOUT_SQL") : null;
                var capability = new Capability(capabilityVersion, newlyEnabled.stream().sorted().toList(), sentTools.stream().sorted().toList(), updatedRequestSent, acknowledged, attempted, succeeded, sql, correctionTriggered, correctionTriggered ? sql : null, falseNoToolsClaim, failure);
                return new Result(assistant.content(), List.copyOf(events), List.copyOf(loaded), List.copyOf(responses), List.copyOf(skillEvents), capability, List.copyOf(sqlEvidence));
            }
            history.add(assistant);
            for (var call : assistant.toolCalls()) {
                if (updatedRequestSent && newlyEnabled.contains(call.name()) && permissions.contains(call.name())) acknowledged = true;
                String requestedSkill = skillName(call.name(), call.arguments());
                ToolResult result;
                SkillProvisioner.ProvisionedSkill skillSnapshot = null;
                if ("load_skill".equals(call.name())) emit(skillEvents, new SkillEvent(trialId, requestedSkill, "REQUESTED", profile.skillMode().name(), true, false, null, java.time.Instant.now().toString(), round));
                if (requestedSkill != null && loadedNames.contains(requestedSkill)) {
                    result = ToolResult.failure("SKILL_ALREADY_LOADED", "Skill is already loaded");
                } else if ("load_skill".equals(call.name())) {
                    var outcome = executor.executeSkill(permissions, call.arguments(), skills, mapper);
                    result = outcome.result(); skillSnapshot = outcome.skill();
                } else {
                    result = executor.execute(permissions, call.id(), call.name(), call.arguments());
                }
                if (result.success() && requestedSkill != null) {
                    var skill = skillSnapshot;
                    loaded.add(skill);
                    loadedNames.add(requestedSkill);
                    emit(skillEvents, new SkillEvent(trialId, requestedSkill, "LOADED", profile.skillMode().name(), true, true, skill.instructionsSha256(), skill.loadedAt(), round));
                    ExperimentTestHook.pause("skill-loaded");
                } else if ("load_skill".equals(call.name())) {
                    String previousHash = loaded.stream().filter(s -> s.name().equals(requestedSkill)).map(SkillProvisioner.ProvisionedSkill::instructionsSha256).findFirst().orElse(null);
                    emit(skillEvents, new SkillEvent(trialId, requestedSkill, "SKILL_ALREADY_LOADED".equals(result.errorCode()) ? "DUPLICATE" : "FAILED", profile.skillMode().name(), true, false, previousHash, java.time.Instant.now().toString(), round));
                }
                events.add(new ToolEvent(round, call.id(), call.name(), call.arguments(), result.success(), result.errorCode()));
                if ("execute_readonly_sql".equals(call.name()) && result.success())
                    sqlEvidence.add(new SqlEvidence(call.id(), call.arguments(), result.content()));
                history.add(LlmMessage.tool(call.id(), result.toModelContent()));
            }
        }
        throw new IllegalStateException("Maximum model calls exceeded");
    }

    private static boolean claimsNoTools(String answer) {
        return java.util.regex.Pattern.compile("(?i)(没有|无法|不能|不可|不具备|缺少|无权|未提供|未配置|不支持).{0,30}(数据库|查询|工具|sql|访问)|(?:database|sql|tools?).{0,30}(?:unavailable|not available|cannot|no access)|(?:cannot|unable|no access|no).{0,30}(?:database|query|tools?|sql)").matcher(answer).find();
    }

    private void emit(List<SkillEvent> events, SkillEvent event) {
        if (store != null) {
            try { store.appendSkillEvent(event.trialId(), events.size() + 1, event); }
            catch (java.io.IOException e) { throw new java.io.UncheckedIOException("Cannot persist Skill event", e); }
        }
        events.add(event);
    }

    private String skillName(String tool, String arguments) {
        if (!"load_skill".equals(tool)) return null;
        try {
            var name = mapper.readTree(arguments).path("name");
            return name.isTextual() ? name.asText() : null;
        } catch (java.io.IOException | IllegalArgumentException e) { return null; }
    }

    public record ToolEvent(int round, String id, String name, String arguments, boolean success, String errorCode) { }
    public record SqlEvidence(String toolCallId, String arguments, String result) { }
    public record SkillEvent(String trialId, String skillName, String eventType, String provisionMode,
            boolean loadRequested, boolean loadSucceeded, String skillContentHash, String loadedAt, int llmCallNo) { }
    public record Result(String answer, List<ToolEvent> toolEvents,
            List<SkillProvisioner.ProvisionedSkill> skills, List<LlmResponse> responses, List<SkillEvent> skillEvents, Capability capability,
            List<SqlEvidence> sqlEvidence) { }
    public record Capability(int capabilityVersionAfter, List<String> newlyEnabledTools, List<String> nextRequestTools,
            boolean updatedRequestSent, boolean toolsAcknowledged, boolean databaseToolAttempted, boolean databaseToolSucceeded,
            boolean sqlExecuted, boolean correctionTriggered, Boolean correctionSucceeded, boolean falseNoToolsClaim, String failureCategory) { }
}
