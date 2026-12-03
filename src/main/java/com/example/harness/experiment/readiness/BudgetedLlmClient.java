package com.example.harness.experiment.readiness;

import com.example.harness.llm.LlmClient;
import com.example.harness.llm.model.LlmRequest;
import com.example.harness.llm.model.LlmResponse;

public final class BudgetedLlmClient implements LlmClient {
    private final LlmClient delegate;
    private final BudgetController budget;
    public BudgetedLlmClient(LlmClient delegate, BudgetController budget) { this.delegate = delegate; this.budget = budget; }
    @Override public LlmResponse complete(LlmRequest request) {
        budget.beforeRequest();
        LlmResponse response;
        try { response = delegate.complete(request); }
        catch (RuntimeException e) { budget.markUncertain(); throw e; }
        long prompt = response.usage().promptTokens(), completion = response.usage().completionTokens();
        budget.afterResponse(prompt < 0 ? null : prompt, completion < 0 ? null : completion);
        return response;
    }
}
