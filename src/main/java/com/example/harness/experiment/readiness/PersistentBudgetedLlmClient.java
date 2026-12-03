package com.example.harness.experiment.readiness;

import com.example.harness.llm.LlmClient;
import com.example.harness.llm.model.LlmRequest;
import com.example.harness.llm.model.LlmResponse;
import java.io.UncheckedIOException;

/** Persists the reservation before invoking the client; failure leaves the reservation unresolved. */
public final class PersistentBudgetedLlmClient implements LlmClient {
    private final LlmClient delegate; private final PersistentBudget budget; private final String trialId; private final boolean reserveOnTransport; private int callNo;
    public PersistentBudgetedLlmClient(LlmClient delegate, PersistentBudget budget, String trialId) { this(delegate, budget, trialId, false); }
    public PersistentBudgetedLlmClient(LlmClient delegate, PersistentBudget budget, String trialId, boolean reserveOnTransport) { this.delegate = delegate; this.budget = budget; this.trialId = trialId; this.reserveOnTransport = reserveOnTransport; }
    public void reserveSerialized(long inputEstimate) throws java.io.IOException {
        if (!reserveOnTransport || callNo < 1) throw new IllegalStateException("Unexpected transport reservation");
        budget.reserveEstimated(trialId, callNo, inputEstimate);
    }
    @Override public LlmResponse complete(LlmRequest request) {
        int current = ++callNo;
        if (request.maxOutputTokens() != null && request.maxOutputTokens() > budget.maxOutputTokens()) throw new IllegalArgumentException("Requested output cap exceeds budget");
        int outputLimit = request.maxOutputTokens() == null ? budget.maxOutputTokens() : request.maxOutputTokens();
        if (!reserveOnTransport) try { budget.reserve(trialId, current); } catch (java.io.IOException e) { throw new UncheckedIOException(e); }
        LlmResponse response = delegate.complete(new LlmRequest(request.messages(), request.toolDefinitions(), outputLimit));
        long prompt = response.usage().promptTokens(), completion = response.usage().completionTokens();
        long hit = response.usage().promptCacheHitTokens(), miss = response.usage().promptCacheMissTokens();
        try { budget.response(trialId, current, prompt < 0 ? null : prompt, completion < 0 ? null : completion,
                hit < 0 ? null : hit, miss < 0 ? null : miss); }
        catch (java.io.IOException e) { throw new UncheckedIOException(e); }
        return response;
    }
}
