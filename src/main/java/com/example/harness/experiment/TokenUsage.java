package com.example.harness.experiment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;

/** Parses only the explicitly identified OpenAI Chat Completions convention. */
public record TokenUsage(Long prompt, Long completion, Long reasoning, Long cacheRead, Long cacheWrite, Long cacheMiss, JsonNode raw) {
    public static TokenUsage parse(byte[] response) throws IOException {
        return parse(response, Convention.OPENAI_CHAT_COMPLETIONS);
    }
    public static TokenUsage parse(byte[] response, Convention convention) throws IOException {
        JsonNode usage = new ObjectMapper().readTree(response).path("usage");
        if (convention == Convention.ANTHROPIC_MESSAGES) {
            return new TokenUsage(value(usage.path("input_tokens")), value(usage.path("output_tokens")), null,
                    value(usage.path("cache_read_input_tokens")), value(usage.path("cache_creation_input_tokens")), null, usage.isObject() ? usage : null);
        }
        Long prompt = value(usage.path("prompt_tokens"));
        Long detailHit = value(usage.path("prompt_tokens_details").path("cached_tokens"));
        Long deepSeekHit = value(usage.path("prompt_cache_hit_tokens"));
        Long deepSeekMiss = value(usage.path("prompt_cache_miss_tokens"));
        Long cacheHit = detailHit != null ? detailHit : deepSeekHit;
        if (detailHit != null && deepSeekHit != null && !detailHit.equals(deepSeekHit)) { cacheHit = null; deepSeekMiss = null; }
        if (prompt != null && ((cacheHit != null && cacheHit > prompt) || (deepSeekMiss != null && deepSeekMiss > prompt)
                || (cacheHit != null && deepSeekMiss != null && deepSeekMiss != prompt - cacheHit))) { cacheHit = null; deepSeekMiss = null; }
        return new TokenUsage(value(usage.path("prompt_tokens")), value(usage.path("completion_tokens")),
                value(usage.path("completion_tokens_details").path("reasoning_tokens")),
                cacheHit, null, deepSeekMiss,
                usage.isObject() ? usage : null);
    }
    public enum Convention { OPENAI_CHAT_COMPLETIONS, ANTHROPIC_MESSAGES }
    private static Long value(JsonNode node) { return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= 0 ? node.longValue() : null; }
    public static Long total(List<TokenUsage> calls, java.util.function.Function<TokenUsage, Long> field) {
        if (calls.isEmpty() || calls.stream().anyMatch(c -> field.apply(c) == null)) return null;
        long sum = 0;
        for (var call : calls) sum = Math.addExact(sum, field.apply(call));
        return sum;
    }
}
