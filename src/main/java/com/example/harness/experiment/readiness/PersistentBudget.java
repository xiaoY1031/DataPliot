package com.example.harness.experiment.readiness;

import com.example.harness.experiment.ExperimentResultStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/** Fail-closed persisted reservation ledger. A reserved request is never silently forgotten. */
public final class PersistentBudget {
    private final BudgetLimits limits;
    private final ExperimentResultStore store;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Path statePath, lockPath;
    private final int maxOutputTokens;
    private final Long stopCostNanos;
    private static final long INPUT_CONTEXT_BOUND = 1_048_576L;
    private static final long MISS_NANOS = 2_000L, HIT_NANOS = 40L, OUTPUT_NANOS = 8_000L;
    public PersistentBudget(ExperimentResultStore store, BudgetLimits limits, int maxOutputTokens) throws IOException {
        this(store, limits, maxOutputTokens, null);
    }
    /** Optional DeepSeek Flash peak-price guard, with a full documented context reserved per request. */
    public PersistentBudget(ExperimentResultStore store, BudgetLimits limits, int maxOutputTokens, Long stopCostNanos) throws IOException {
        if (maxOutputTokens < 1 || maxOutputTokens > limits.maxCompletionTokens() || maxOutputTokens > limits.maxTotalTokens()) throw new IllegalArgumentException("Invalid output cap");
        if (stopCostNanos != null && stopCostNanos < 1) throw new IllegalArgumentException("Invalid cost cap");
        this.store = store; this.limits = limits; this.maxOutputTokens = maxOutputTokens;
        this.stopCostNanos = stopCostNanos;
        this.statePath = store.directory().resolve("budget/state.json"); this.lockPath = store.directory().resolve("budget/.lock");
        Files.createDirectories(lockPath.getParent());
        withLock(s -> { if (s.config == null) { s.config = configuration(); s.runStartedMillis = Instant.now().toEpochMilli(); s.peakCostComplete = stopCostNanos != null; if (stopCostNanos != null) s.peakCostNanos = 0L; } else if (!s.config.equals(configuration())) throw new IllegalStateException("Budget configuration changed"); });
    }
    public void beginTrial(String trialId, boolean attempt) throws IOException {
        if (trialId == null || !trialId.matches("[A-Za-z0-9-]+")) throw new IllegalArgumentException("Invalid trial ID");
        withLock(s -> {
            check(s, false);
            if (s.activeTrial != null || s.inFlight) throw new IllegalStateException("Unresolved trial or request");
            if (s.trials >= limits.maxTrials() || (attempt && s.attempts >= limits.maxAttempts())) throw new IllegalStateException("Trial budget exhausted");
            s.trials++; if (attempt) s.attempts++; s.activeTrial = trialId; s.trialRequests = 0; s.trialPrompt = 0; s.trialInputLimit = 30_000; s.trialStartedMillis = Instant.now().toEpochMilli();
        });
    }
    /** A single comparison batch continues the existing counters and cost ceiling. */
    public void beginComparisonTrial(String trialId, String comparisonRunId) throws IOException {
        if (trialId == null || !trialId.matches("[A-Za-z0-9-]+") || comparisonRunId == null || !comparisonRunId.matches("[A-Za-z0-9-]+")) throw new IllegalArgumentException("Invalid comparison identity");
        withLock(s -> {
            long now = Instant.now().toEpochMilli();
            if (s.tripped || s.unknown || s.inFlight || s.activeTrial != null || s.pendingCallNo != 0 || s.pendingCostNanos != 0
                    || s.pendingPromptEstimate != null || s.pendingPromptBound != null || s.requests >= limits.maxRequests()) throw new IllegalStateException("Existing budget is unavailable");
            if (s.comparisonRunId == null) { s.comparisonRunId = comparisonRunId; s.comparisonStartedMillis = now; }
            int comparisonLimit = limits.maxRequests() == 400 ? 32 : 30;
            if (!comparisonRunId.equals(s.comparisonRunId) || now < s.comparisonStartedMillis || now - s.comparisonStartedMillis >= limits.maxRunDuration().toMillis() || s.comparisonTrials >= comparisonLimit) throw new IllegalStateException("Comparison budget unavailable or expired");
            s.comparisonTrials++; s.activeTrial = trialId; s.activeComparison = true; s.trialRequests = 0; s.trialPrompt = 0; s.trialInputLimit = limits.maxRequests() == 400 ? 100_000 : 30_000; s.trialStartedMillis = now;
        });
    }
    /** One separately identified diagnostic shares the existing run's request and cost limits. */
    public void beginDiagnosticTrial(String trialId) throws IOException {
        beginDiagnosticTrial(trialId, "shop-count");
    }
    public void beginDiagnosticTrial(String trialId, String caseId) throws IOException {
        if (trialId == null || !trialId.matches("[A-Za-z0-9-]+")) throw new IllegalArgumentException("Invalid trial ID");
        if (!"shop-count".equals(caseId) && !"order-status-october-2026".equals(caseId)) throw new IllegalArgumentException("Invalid diagnostic case");
        withLock(s -> {
            check(s, false);
            if (("shop-count".equals(caseId) ? s.diagnosticTrialId : s.orderDiagnosticTrialId) != null || s.activeTrial != null || s.inFlight) throw new IllegalStateException("Diagnostic unavailable or prior request unresolved");
            if ("shop-count".equals(caseId)) s.diagnosticTrialId = trialId; else s.orderDiagnosticTrialId = trialId;
            s.activeTrial = trialId; s.trialRequests = 0; s.trialPrompt = 0; s.trialInputLimit = 30_000; s.trialStartedMillis = Instant.now().toEpochMilli();
        });
    }
    /** One additional authorized order-evidence-v2 diagnostic; prior diagnostics remain recorded. */
    public void beginOrderEvidenceV2DiagnosticTrial(String trialId) throws IOException {
        if (trialId == null || !trialId.matches("[A-Za-z0-9-]+")) throw new IllegalArgumentException("Invalid trial ID");
        withLock(s -> {
            check(s, false);
            if (s.orderDiagnosticTrialId == null || s.orderEvidenceV2DiagnosticTrialId != null || s.activeTrial != null || s.inFlight) throw new IllegalStateException("Order v2 diagnostic unavailable or prior request unresolved");
            s.orderEvidenceV2DiagnosticTrialId = trialId; s.activeTrial = trialId; s.trialRequests = 0; s.trialPrompt = 0; s.trialInputLimit = 30_000; s.trialStartedMillis = Instant.now().toEpochMilli();
        });
    }
    /** Four explicitly authorized supplemental attempts share the original run ledger. */
    public void beginSupplementalAttempt(String attemptId) throws IOException {
        if (attemptId == null || !attemptId.matches("[A-Za-z0-9-]+")) throw new IllegalArgumentException("Invalid attempt ID");
        withLock(s -> {
            check(s, false);
            if (s.activeTrial != null || s.inFlight || s.attempts >= 4) throw new IllegalStateException("Attempt unavailable or prior request unresolved");
            s.attempts++; s.activeTrial = attemptId; s.trialRequests = 0; s.trialPrompt = 0; s.trialInputLimit = 60_000; s.trialStartedMillis = Instant.now().toEpochMilli();
        });
    }
    public void reserve(String trialId, int callNo) throws IOException {
        reserve(trialId, callNo, null);
    }

    /** The caller must derive this bound from the final request using a validated tokenizer. */
    public void reserve(String trialId, int callNo, Long inputUpperBound) throws IOException {
        reserve(trialId, callNo, inputUpperBound, false);
    }

    /** Estimate is used for token limits only; cost always reserves the full context. */
    public void reserveEstimated(String trialId, int callNo, long inputEstimate) throws IOException {
        reserve(trialId, callNo, inputEstimate, true);
    }

    private void reserve(String trialId, int callNo, Long inputUpperBound, boolean estimated) throws IOException {
        if (inputUpperBound != null && (inputUpperBound < 0 || inputUpperBound > INPUT_CONTEXT_BOUND)) throw new IllegalArgumentException("Invalid input token bound");
        withLock(s -> {
            check(s, true);
            if (!trialId.equals(s.activeTrial) || s.inFlight || callNo != s.trialRequests + 1) throw new IllegalStateException("Request correlation mismatch");
            if (s.requests >= limits.maxRequests() || s.trialRequests >= limits.maxRequestsPerTrial()
                    || s.prompt >= limits.maxPromptTokens() || s.completion >= limits.maxCompletionTokens()
                    || limits.maxCompletionTokens() - s.completion < maxOutputTokens
                    || s.prompt >= limits.maxTotalTokens() - s.completion
                    || limits.maxTotalTokens() - s.completion - s.prompt < maxOutputTokens) throw new IllegalStateException("Budget exhausted");
            long trialLimit = s.trialInputLimit == 0 ? 30_000 : s.trialInputLimit;
            if (inputUpperBound != null && (s.trialPrompt > trialLimit || inputUpperBound > trialLimit - s.trialPrompt
                    || inputUpperBound > limits.maxPromptTokens() - s.prompt
                    || inputUpperBound > limits.maxTotalTokens() - s.prompt - s.completion - maxOutputTokens)) throw new IllegalStateException("Input token budget exhausted");
            if (stopCostNanos != null) {
                long reservation = Math.addExact(Math.multiplyExact(inputUpperBound == null || estimated ? INPUT_CONTEXT_BOUND : inputUpperBound, MISS_NANOS), Math.multiplyExact((long) maxOutputTokens, OUTPUT_NANOS));
                long settled = s.peakCostComplete && s.peakCostNanos != null ? s.peakCostNanos : s.costUpperBoundNanos;
                if (settled > stopCostNanos || reservation > stopCostNanos - settled) throw new IllegalStateException("Cost reservation exceeds stop threshold");
                s.pendingCostNanos = reservation;
            }
            s.requests++; s.trialRequests++; s.inFlight = true; s.pendingCallNo = callNo; s.pendingPromptBound = estimated ? null : inputUpperBound;
            s.pendingPromptEstimate = estimated ? inputUpperBound : null; s.estimatedMode = estimated;
        });
    }
    public void response(String trialId, int callNo, Long prompt, Long completion) throws IOException {
        response(trialId, callNo, prompt, completion, null, null);
    }
    public void response(String trialId, int callNo, Long prompt, Long completion, Long cacheHit, Long cacheMiss) throws IOException {
        withLock(s -> {
            if (!trialId.equals(s.activeTrial) || !s.inFlight || callNo != s.pendingCallNo) throw new IllegalStateException("Response correlation mismatch");
            s.inFlight = false; s.pendingCallNo = 0;
            if (prompt == null || completion == null || prompt < 0 || completion < 0) { s.unknown = true; s.tripped = true; s.peakCostComplete = false; s.peakCostNanos = null; return; }
            if (s.pendingPromptBound != null && prompt > s.pendingPromptBound) { s.unknown = true; s.tripped = true; }
            s.pendingPromptBound = null;
            try { s.prompt = Math.addExact(s.prompt, prompt); s.trialPrompt = Math.addExact(s.trialPrompt, prompt); s.completion = Math.addExact(s.completion, completion); }
            catch (ArithmeticException e) { s.unknown = true; s.tripped = true; return; }
            if (stopCostNanos != null) {
                try {
                    long upper = Math.addExact(Math.multiplyExact(prompt, MISS_NANOS), Math.multiplyExact(completion, OUTPUT_NANOS));
                    s.costUpperBoundNanos = Math.addExact(s.costUpperBoundNanos, upper);
                    if (cacheHit == null || cacheMiss == null || cacheHit < 0 || cacheMiss < 0 || cacheHit > prompt || cacheMiss != prompt - cacheHit) { s.peakCostComplete = false; s.peakCostNanos = null; }
                    else if (s.peakCostComplete && s.peakCostNanos != null) s.peakCostNanos = Math.addExact(s.peakCostNanos, Math.addExact(Math.addExact(Math.multiplyExact(cacheHit, HIT_NANOS), Math.multiplyExact(cacheMiss, MISS_NANOS)), Math.multiplyExact(completion, OUTPUT_NANOS)));
                    if (upper > s.pendingCostNanos || s.costUpperBoundNanos >= stopCostNanos) s.tripped = true;
                    s.pendingCostNanos = 0;
                } catch (ArithmeticException e) { s.peakCostComplete = false; s.peakCostNanos = null; s.unknown = true; s.tripped = true; return; }
            }
            if (s.prompt >= limits.maxPromptTokens() || s.completion >= limits.maxCompletionTokens()
                    || s.completion >= limits.maxTotalTokens() || s.prompt >= limits.maxTotalTokens() - s.completion
                    || (s.estimatedMode && s.trialPrompt >= (s.trialInputLimit == 0 ? 30_000 : s.trialInputLimit))) s.tripped = true;
            s.pendingPromptEstimate = null;
        });
    }
    public void endTrial(String id) throws IOException {
        withLock(s -> { if (!id.equals(s.activeTrial) || s.inFlight) throw new IllegalStateException("Trial is unresolved"); s.activeTrial = null; s.activeComparison = false; });
    }
    /** Explicitly defer an uncertain trial only after all reserved requests have settled. */
    public void deferSettledTrial(String id) throws IOException {
        withLock(s -> {
            if (!id.equals(s.activeTrial) || s.inFlight || s.unknown || s.pendingCallNo != 0 || s.pendingCostNanos != 0 || s.pendingPromptEstimate != null || s.pendingPromptBound != null)
                throw new IllegalStateException("Trial has an unresolved request or usage");
            s.activeTrial = null; s.activeComparison = false;
        });
    }
    public State snapshot() throws IOException { final State[] output = new State[1]; withLock(s -> output[0] = mapper.convertValue(s, State.class)); return output[0]; }
    public int maxOutputTokens() { return maxOutputTokens; }
    private void check(State s, boolean trial) {
        long now = Instant.now().toEpochMilli();
        long started = s.activeComparison ? s.comparisonStartedMillis : s.runStartedMillis;
        if (now < started || (trial && now < s.trialStartedMillis) || s.tripped || s.unknown
                || now - started >= limits.maxRunDuration().toMillis()
                || (trial && now - s.trialStartedMillis >= limits.maxTrialDuration().toMillis())) throw new IllegalStateException("Budget is unavailable or expired");
    }
    private Map<String, Long> configuration() {
        Map<String, Long> out = new LinkedHashMap<>();
        out.put("maxTrials", (long) limits.maxTrials()); out.put("maxAttempts", (long) limits.maxAttempts()); out.put("maxRequests", (long) limits.maxRequests());
        out.put("maxPromptTokens", limits.maxPromptTokens()); out.put("maxCompletionTokens", limits.maxCompletionTokens()); out.put("maxTotalTokens", limits.maxTotalTokens());
        out.put("maxRequestsPerTrial", (long) limits.maxRequestsPerTrial()); out.put("maxTrialMillis", limits.maxTrialDuration().toMillis()); out.put("maxRunMillis", limits.maxRunDuration().toMillis()); out.put("maxOutputTokens", (long) maxOutputTokens);
        if (stopCostNanos != null) { out.put("stopCostNanos", stopCostNanos); out.put("inputContextBound", INPUT_CONTEXT_BOUND); out.put("cacheMissNanosPerToken", MISS_NANOS); out.put("cacheHitNanosPerToken", HIT_NANOS); out.put("outputNanosPerToken", OUTPUT_NANOS); }
        return out;
    }
    private void withLock(Consumer<State> operation) throws IOException {
        try (var channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE); var lock = channel.lock()) {
            State s;
            if (Files.exists(statePath) || Files.exists(statePath.resolveSibling("state.json.sha256"))) {
                if (!store.verifyChecked(statePath)) throw new IOException("Budget state integrity failure");
                s = mapper.readValue(statePath.toFile(), State.class);
            } else s = new State();
            operation.accept(s);
            store.writeChecked(statePath, mapper.writeValueAsBytes(s));
        }
    }
    public static final class State {
        public Map<String, Long> config; public long runStartedMillis, trialStartedMillis, prompt, completion;
        public int trials, attempts, requests, trialRequests, pendingCallNo;
        public String activeTrial, diagnosticTrialId, orderDiagnosticTrialId, orderEvidenceV2DiagnosticTrialId; public boolean inFlight, unknown, tripped;
        public long costUpperBoundNanos, pendingCostNanos, trialPrompt, trialInputLimit;
        public Long pendingPromptBound;
        public Long pendingPromptEstimate;
        public boolean estimatedMode;
        public Long peakCostNanos;
        public boolean peakCostComplete;
        public String comparisonRunId;
        public long comparisonStartedMillis;
        public int comparisonTrials;
        public boolean activeComparison;
    }
}
