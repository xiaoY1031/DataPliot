package com.example.harness.experiment.readiness;

import java.util.List;

public record SmokeConfiguration(String runId, List<String> cases, int trials, BudgetLimits limits) {
    public SmokeConfiguration {
        if (runId == null || !runId.matches("smoke-[a-zA-Z0-9-]+") || cases == null || cases.isEmpty() || cases.stream().anyMatch(String::isBlank)
                || trials < 1 || limits == null || trials > limits.maxTrials() || trials > 4 || limits.maxTrials() > 4 || limits.maxRequests() > 12
                || limits.maxTotalTokens() > 30000 || limits.maxRunDuration().compareTo(java.time.Duration.ofMinutes(30)) > 0)
            throw new IllegalArgumentException("Smoke configuration exceeds conservative limits");
        cases = List.copyOf(cases);
    }
}
