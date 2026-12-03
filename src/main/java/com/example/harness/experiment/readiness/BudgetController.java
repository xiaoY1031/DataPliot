package com.example.harness.experiment.readiness;

import java.time.Duration;
import java.util.function.LongSupplier;

/** In-memory prototype: must be durably integrated before use with real traffic. */
public final class BudgetController {
    private final BudgetLimits limits;
    private final LongSupplier clock;
    private final long started;
    private long trialStarted;
    private int trials, attempts, requests, trialRequests;
    private long prompt, completion;
    private boolean unknown, tripped, inFlight, trialActive;
    public BudgetController(BudgetLimits limits) { this(limits, System::nanoTime); }
    public BudgetController(BudgetLimits limits, LongSupplier clock) { this.limits = limits; this.clock = clock; this.started = clock.getAsLong(); }
    public synchronized void beginTrial(boolean attempt) {
        checkTime(false);
        if (trialActive || inFlight) throw new IllegalStateException("A trial is already active");
        if (++trials > limits.maxTrials() || (attempt && ++attempts > limits.maxAttempts())) trip("Trial or attempt limit");
        trialActive = true; trialRequests = 0; trialStarted = clock.getAsLong();
    }
    public synchronized void endTrial() { if (inFlight) throw new IllegalStateException("Request is unresolved"); trialActive = false; }
    public synchronized void beforeRequest() {
        if (!trialActive || inFlight) throw new IllegalStateException("Invalid request lifecycle");
        checkTime(true);
        if (unknown || tripped || requests >= limits.maxRequests() || trialRequests >= limits.maxRequestsPerTrial()
                || prompt >= limits.maxPromptTokens() || completion >= limits.maxCompletionTokens() || totalExceeded()) trip("Request or token budget exhausted");
        requests++; trialRequests++; inFlight = true;
    }
    public synchronized void afterResponse(Long promptTokens, Long completionTokens) {
        if (!inFlight) throw new IllegalStateException("No request in flight");
        inFlight = false;
        if (promptTokens == null || completionTokens == null || promptTokens < 0 || completionTokens < 0) { unknown = true; tripped = true; return; }
        try { prompt = Math.addExact(prompt, promptTokens); completion = Math.addExact(completion, completionTokens); }
        catch (ArithmeticException e) { unknown = true; tripped = true; throw e; }
        if (prompt >= limits.maxPromptTokens() || completion >= limits.maxCompletionTokens() || totalExceeded()) tripped = true;
    }
    public synchronized void markUncertain() { if (!inFlight) throw new IllegalStateException("No request in flight"); unknown = true; tripped = true; }
    public synchronized boolean isTripped() { return tripped; }
    public synchronized boolean isUncertain() { return inFlight || unknown; }
    public synchronized int requestsSentOrReserved() { return requests; }
    private void checkTime(boolean trial) {
        if (tripped || elapsed(started).compareTo(limits.maxRunDuration()) >= 0 || (trial && elapsed(trialStarted).compareTo(limits.maxTrialDuration()) >= 0)) trip("Time limit");
    }
    private Duration elapsed(long time) { return Duration.ofNanos(Math.max(0, clock.getAsLong() - time)); }
    private boolean totalExceeded() { return completion >= limits.maxTotalTokens() || prompt >= limits.maxTotalTokens() - completion; }
    private void trip(String reason) { tripped = true; throw new IllegalStateException(reason); }
}
