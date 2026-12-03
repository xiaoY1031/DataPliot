package com.example.harness.experiment.readiness;

import java.time.Duration;

/** Limits must be explicit and positive; token usage can remain unknown. */
public record BudgetLimits(int maxTrials, int maxAttempts, int maxRequests, long maxPromptTokens,
        long maxCompletionTokens, long maxTotalTokens, int maxRequestsPerTrial,
        Duration maxTrialDuration, Duration maxRunDuration) {
    public BudgetLimits {
        if (maxTrials < 1 || maxAttempts < 1 || maxRequests < 1 || maxPromptTokens < 1 || maxCompletionTokens < 1 || maxTotalTokens < 1 || maxRequestsPerTrial < 1
                || maxTrialDuration == null || maxTrialDuration.isZero() || maxTrialDuration.isNegative()
                || maxRunDuration == null || maxRunDuration.isZero() || maxRunDuration.isNegative()) throw new IllegalArgumentException("All budget limits must be positive");
    }
}
