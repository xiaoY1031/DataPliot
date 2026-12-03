package com.example.harness.experiment;

import com.example.harness.experiment.readiness.BudgetLimits;
import com.example.harness.experiment.readiness.PersistentBudget;
import com.example.harness.experiment.readiness.PersistentBudgetedLlmClient;
import com.example.harness.llm.LlmClient;
import com.example.harness.llm.model.*;
import com.example.harness.skill.SkillLoader;
import com.example.harness.tool.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** Local synthetic transport only. This entry point cannot access real models or databases. */
public final class ComparisonMockCli {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Use: ComparisonMockCli <new output directory> <seed>");
        run(Path.of(args[0]), Long.parseLong(args[1]));
    }

    public static void run(Path directory, long seed) throws Exception {
        var mapper = new ObjectMapper();
        var schedule = new ComparisonSchedule().create("comparison-mock", seed);
        var store = new ExperimentResultStore(directory, mapper);
        Path manifest = directory.resolve("manifest.json");
        var config = mapper.readTree(mapper.writeValueAsBytes(Map.of("mode", "SYNTHETIC_COMPARISON", "seed", seed, "schedule", schedule,
                "model", "scripted-local", "jdbc", "synthetic", "realCostCny", 0)));
        if (Files.exists(manifest)) {
            if (!store.verifyChecked(manifest) || !mapper.readTree(Files.readAllBytes(manifest)).equals(config)) throw new IllegalStateException("Manifest mismatch");
        } else {
            if (Files.exists(directory)) try (var entries = Files.list(directory)) {
                if (entries.findAny().isPresent()) throw new IllegalStateException("Nonempty output directory");
            }
            store.writeChecked(manifest, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(config));
        }
        var limits = new BudgetLimits(30, 1, 240, 30000, 30000, 60000, 8, Duration.ofMinutes(2), Duration.ofDays(1));
        var budget = new PersistentBudget(store, limits, 100);
        var loader = new SkillLoader("skills");
        Map<String,String> prompts = new HashMap<>();
        mapper.readTree(Path.of("evaluation/cases.json").toFile()).path("cases").forEach(c -> prompts.put(c.path("caseId").asText(), c.path("prompt").asText()));
        var registry = ExperimentCli.syntheticRegistry(ExperimentCli.productionDefinitions(mapper, loader), loader);
        var executor = new ExperimentToolExecutor(new ToolExecutor(registry, mapper));
        var profile = AgentExecutionProfile.forGroup("D");
        for (var trial : schedule) {
            var state = store.state(trial.id());
            if (state == ExperimentResultStore.State.COMPLETED) continue;
            if (state != ExperimentResultStore.State.NOT_STARTED || budget.snapshot().activeTrial != null) throw new IllegalStateException("Uncertain or invalid trial: " + trial.id());
            budget.beginTrial(trial.id(), false);
            store.markStarted(trial.id());
            var script = new ScriptedModel("IMPROVED".equals(trial.toolPolicy()));
            var runtime = new ExperimentAgentRuntime(new PersistentBudgetedLlmClient(script, budget, trial.id()), executor,
                    new ScopedToolSet(registry, profile), new SkillProvisioner(loader, Path.of("skills")), mapper);
            long start = System.nanoTime();
            String system = Files.readString(Path.of("src/main/resources/prompts/system.md"));
            if ("IMPROVED".equals(trial.answerPolicy())) system += "\n" + Files.readString(Path.of("src/main/resources/prompts/order-evidence-v3.md"));
            String prompt = prompts.get(trial.caseId());
            if (prompt == null || prompt.isBlank()) throw new IllegalStateException("Missing case prompt: " + trial.caseId());
            var result = runtime.run(trial.id(), profile, system, prompt, true, "IMPROVED".equals(trial.toolPolicy()));
            Map<String,Object> record = new LinkedHashMap<>();
            record.put("trialId", trial.id()); record.put("status", "COMPLETED"); record.put("condition", trial);
            record.put("capability", result.capability()); record.put("toolCalls", result.toolEvents()); record.put("sqlEvidence", result.sqlEvidence());
            record.put("answer", result.answer()); record.put("answerStatus", "REVIEW_REQUIRED");
            record.put("requestCount", result.responses().size()); record.put("promptTokens", result.responses().size() * 10);
            record.put("completionTokens", result.responses().size() * 5); record.put("cacheTokens", 0); record.put("actualCostCny", 0);
            record.put("wallTimeMs", (System.nanoTime() - start) / 1_000_000);
            store.complete(trial.id(), record);
            budget.endTrial(trial.id());
        }
        var rows = new ArrayList<com.fasterxml.jackson.databind.JsonNode>();
        for (var trial : schedule) if (store.state(trial.id()) == ExperimentResultStore.State.COMPLETED) rows.add(store.readCompleted(trial.id()));
        Map<String,Object> summary = new LinkedHashMap<>();
        summary.put("kind", "SYNTHETIC_ONLY"); summary.put("planned", schedule.size()); summary.put("completed", rows.size());
        summary.put("sqlSucceeded", rows.stream().filter(r -> r.path("capability").path("sqlExecuted").asBoolean()).count());
        summary.put("toolsExposed", rows.stream().filter(r -> r.path("capability").path("updatedRequestSent").asBoolean()).count());
        summary.put("toolsAdopted", rows.stream().filter(r -> r.path("capability").path("toolsAcknowledged").asBoolean()).count());
        summary.put("correctionTriggered", rows.stream().filter(r -> r.path("capability").path("correctionTriggered").asBoolean()).count());
        summary.put("correctionSqlSucceeded", rows.stream().filter(r -> r.path("capability").path("correctionSucceeded").asBoolean()).count());
        summary.put("reviewRequired", rows.stream().filter(r -> "REVIEW_REQUIRED".equals(r.path("answerStatus").asText())).count());
        summary.put("requests", rows.stream().mapToInt(r -> r.path("requestCount").asInt()).sum());
        summary.put("mockPromptTokens", rows.stream().mapToInt(r -> r.path("promptTokens").asInt()).sum());
        summary.put("mockCompletionTokens", rows.stream().mapToInt(r -> r.path("completionTokens").asInt()).sum());
        summary.put("budgetRequests", budget.snapshot().requests); summary.put("actualCostCny", 0);
        Map<String,Object> strata = new LinkedHashMap<>();
        for (int phase : List.of(1, 2)) for (String caseId : List.of("shop-count", "order-status-october-2026")) for (String condition : List.of("BASELINE", "IMPROVED")) {
            final int selectedPhase = phase;
            var planned = schedule.stream().filter(t -> t.phase() == selectedPhase && t.caseId().equals(caseId)
                    && (selectedPhase == 1 ? t.toolPolicy() : t.answerPolicy()).equals(condition)).toList();
            if (planned.isEmpty()) continue;
            var ids = planned.stream().map(ComparisonSchedule.Trial::id).collect(java.util.stream.Collectors.toSet());
            var selected = rows.stream().filter(r -> ids.contains(r.path("trialId").asText())).toList();
            long exposed = selected.stream().filter(r -> r.path("capability").path("updatedRequestSent").asBoolean()).count();
            long adopted = selected.stream().filter(r -> r.path("capability").path("toolsAcknowledged").asBoolean()).count();
            long corrected = selected.stream().filter(r -> r.path("capability").path("correctionTriggered").asBoolean()).count();
            long correctedSql = selected.stream().filter(r -> r.path("capability").path("correctionSucceeded").asBoolean()).count();
            long sql = selected.stream().filter(r -> r.path("capability").path("sqlExecuted").asBoolean()).count();
            Map<String,Object> measures = new LinkedHashMap<>();
            measures.put("completion", rate(selected.size(), planned.size())); measures.put("exposure", rate(exposed, selected.size()));
            measures.put("adoption", rate(adopted, selected.size())); measures.put("sqlSuccess", rate(sql, selected.size()));
            measures.put("correctionTriggered", rate(corrected, selected.size())); measures.put("correctionSqlSuccess", rate(correctedSql, corrected));
            measures.put("answerPass", rate(0, 0)); measures.put("answerReviewRequired", selected.size());
            measures.put("requests", selected.stream().mapToInt(r -> r.path("requestCount").asInt()).sum());
            strata.put(phase + "/" + caseId + "/" + condition, measures);
        }
        summary.put("strata", strata);
        store.writeChecked(directory.resolve("summary.json"), mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(summary));
    }

    private static Map<String, Long> rate(long numerator, long denominator) { return Map.of("numerator", numerator, "denominator", denominator); }

    private static final class ScriptedModel implements LlmClient {
        private int calls;
        private final boolean improved;
        private ScriptedModel(boolean improved) { this.improved = improved; }
        public LlmResponse complete(LlmRequest request) {
            calls++;
            if (calls == 2) {
                boolean notice = request.messages().stream().anyMatch(m -> m.content() != null && m.content().contains("tool_capabilities_updated"));
                var names = request.toolDefinitions().stream().map(ToolDefinition::name).collect(java.util.stream.Collectors.toSet());
                if (notice != improved || !names.containsAll(AgentExecutionProfile.DATABASE_TOOLS)) throw new IllegalStateException("Tool condition mismatch");
            }
            LlmMessage message;
            if (calls == 1) message = LlmMessage.assistant("", List.of(new LlmToolCall("skill", "function", "load_skill", "{\"name\":\"database-exploration\"}")), "mock reasoning");
            else if (calls == 2) message = LlmMessage.assistant("我没有数据库查询工具", List.of(), "mock reasoning");
            else if (calls == 3) message = LlmMessage.assistant("", List.of(new LlmToolCall("sql", "function", "execute_readonly_sql", "{\"sql\":\"SELECT 1\"}")), "mock reasoning");
            else message = LlmMessage.assistant("Synthetic result; business answer unverified", List.of(), "mock reasoning");
            return new LlmResponse(message, message.toolCalls().isEmpty() ? "stop" : "tool_calls", "scripted-local", new LlmUsage(10, 5, 15, 0, 10));
        }
    }
}
