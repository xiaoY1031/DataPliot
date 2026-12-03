package com.example.harness.experiment;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.io.IOException;
import java.util.function.Function;

/** Deterministic randomized blocks; this class does not invoke a model. */
public final class ExperimentRunner {
    public List<TrialSpec> schedule(String runId, List<String> caseIds, int repeats, long seed,
            List<String> groups) {
        if (runId == null || runId.isBlank() || caseIds.isEmpty() || groups.isEmpty() || repeats < 1) {
            throw new IllegalArgumentException("Invalid schedule");
        }
        Random random = new Random(seed);
        List<TrialSpec> schedule = new ArrayList<>();
        for (String caseId : caseIds) for (int repeat = 1; repeat <= repeats; repeat++) {
            List<String> block = new ArrayList<>(groups);
            Collections.shuffle(block, random);
            for (String group : block) {
                AgentExecutionProfile.forGroup(group);
                String key = runId + "\n" + caseId + "\n" + repeat + "\n" + group;
                String id = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
                schedule.add(new TrialSpec(id, caseId, repeat, group));
            }
        }
        return List.copyOf(schedule);
    }

    public record TrialSpec(String trialId, String caseId, int repeat, String group) { }

    /** Unknown in-flight trials require an explicit decision; they are never silently rerun. */
    public void execute(List<TrialSpec> schedule, ExperimentResultStore store,
            Function<TrialSpec, TrialResult> trialExecutor) throws IOException {
        execute(schedule, store, trialExecutor, null);
    }

    public void execute(List<TrialSpec> schedule, ExperimentResultStore store,
            Function<TrialSpec, TrialResult> trialExecutor, com.example.harness.experiment.readiness.PersistentBudget budget) throws IOException {
        execute(schedule, store, trialExecutor, budget, java.util.Set.of());
    }

    /** A specifically deferred trial remains uncertain and is never executed. */
    public void execute(List<TrialSpec> schedule, ExperimentResultStore store,
            Function<TrialSpec, TrialResult> trialExecutor, com.example.harness.experiment.readiness.PersistentBudget budget,
            java.util.Set<String> deferredTrials) throws IOException {
        execute(schedule, store, trialExecutor, budget, deferredTrials, false);
    }

    public void execute(List<TrialSpec> schedule, ExperimentResultStore store,
            Function<TrialSpec, TrialResult> trialExecutor, com.example.harness.experiment.readiness.PersistentBudget budget,
            java.util.Set<String> deferredTrials, boolean diagnostic) throws IOException {
        execute(schedule, store, trialExecutor, budget, deferredTrials, diagnostic, null);
    }

    public void execute(List<TrialSpec> schedule, ExperimentResultStore store,
            Function<TrialSpec, TrialResult> trialExecutor, com.example.harness.experiment.readiness.PersistentBudget budget,
            java.util.Set<String> deferredTrials, boolean diagnostic, String comparisonRunId) throws IOException {
        if (diagnostic && (budget == null || schedule.size() != 1)) throw new IllegalArgumentException("One diagnostic trial and an existing budget required");
        for (TrialSpec trial : schedule) {
            var state = store.state(trial.trialId());
            if (state == ExperimentResultStore.State.COMPLETED) continue;
            if (state == ExperimentResultStore.State.UNCERTAIN && deferredTrials.contains(trial.trialId())) continue;
            if (state == ExperimentResultStore.State.UNCERTAIN) {
                var decisions = new UncertainTrialManager(store.directory(), new com.fasterxml.jackson.databind.ObjectMapper()).decisions(trial.trialId());
                if (decisions.size() == 1 && "ABANDON".equals(decisions.get(0).path("action").asText())) continue;
            }
            if (state != ExperimentResultStore.State.NOT_STARTED) {
                throw new IllegalStateException("Trial requires recovery decision: " + trial.trialId() + " " + state);
            }
            ExperimentTestHook.pause("before");
            if (budget != null) {
                if (comparisonRunId != null) budget.beginComparisonTrial(trial.trialId(), comparisonRunId);
                else if (diagnostic && "D".equals(trial.group()) && "order-status-october-2026".equals(trial.caseId())) budget.beginOrderEvidenceV2DiagnosticTrial(trial.trialId());
                else if (diagnostic) budget.beginDiagnosticTrial(trial.trialId(), trial.caseId());
                else budget.beginTrial(trial.trialId(), false);
            }
            store.markStarted(trial.trialId());
            ExperimentTestHook.pause("running");
            TrialResult result = trialExecutor.apply(trial);
            if (!trial.trialId().equals(result.trialId()) || !"COMPLETED".equals(result.status())) {
                throw new IllegalStateException("Invalid trial result");
            }
            store.complete(trial.trialId(), result);
            if (store.isProtected() && store.state(trial.trialId()) != ExperimentResultStore.State.COMPLETED) throw new IOException("Committed trial evidence failed verification");
            if (budget != null) budget.endTrial(trial.trialId());
            ExperimentTestHook.pause("completed");
        }
    }

    public record TrialResult(String trialId, String status, String group, String caseId,
            String answer, long wallTimeMs, Integer promptTokens, Integer completionTokens,
            Integer reasoningTokens, Integer cacheTokens, List<ExperimentAgentRuntime.ToolEvent> toolEvents, String answerStatus) {
        public TrialResult(String trialId, String status, String group, String caseId, String answer, long wallTimeMs,
                Integer promptTokens, Integer completionTokens, Integer reasoningTokens, Integer cacheTokens,
                List<ExperimentAgentRuntime.ToolEvent> toolEvents) {
            this(trialId, status, group, caseId, answer, wallTimeMs, promptTokens, completionTokens, reasoningTokens, cacheTokens, toolEvents, null);
        }
        public TrialResult { toolEvents = List.copyOf(toolEvents); }
    }
}
