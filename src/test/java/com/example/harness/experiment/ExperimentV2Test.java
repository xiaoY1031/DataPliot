package com.example.harness.experiment;

import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ExperimentV2Test {
    @Test
    void v1AssertionsPreserveOriginalPassAndFail() throws Exception {
        var pass = new ExperimentRunner.TrialResult("one", "COMPLETED", "A", "shop-count", "店铺总数是 30 家。", 1, null, null, null, null, List.of());
        var fail = new ExperimentRunner.TrialResult("two", "COMPLETED", "B", "shop-count", "店铺总数是 9 家。", 1, null, null, null, null, List.of());
        var result = new V1AssertionAdapter().evaluate(List.of(pass, fail));
        assertEquals("PASSED", result.get(0).path("status").asText());
        assertEquals("FAILED", result.get(1).path("status").asText());
        var summary = new SkillAblationEvaluator().evaluate(List.of(pass, fail), result);
        assertTrue(summary.containsKey("A/shop-count"));
    }

    @Test
    void usageKeepsMissingAndDistinctCacheFields() throws Exception {
        var first = TokenUsage.parse("{\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"completion_tokens_details\":{\"reasoning_tokens\":3},\"prompt_tokens_details\":{\"cached_tokens\":4},\"cache_creation_input_tokens\":99}}".getBytes(StandardCharsets.UTF_8));
        var second = TokenUsage.parse("{\"usage\":{\"prompt_tokens\":2}}".getBytes(StandardCharsets.UTF_8));
        assertEquals(4, first.cacheRead());
        assertNull(first.cacheWrite());
        assertEquals(99, first.raw().path("cache_creation_input_tokens").asInt());
        assertEquals(12, TokenUsage.total(List.of(first, second), TokenUsage::prompt));
        assertNull(TokenUsage.total(List.of(first, second), TokenUsage::completion));
        var anthropic = TokenUsage.parse("{\"usage\":{\"input_tokens\":8,\"output_tokens\":2,\"cache_read_input_tokens\":3,\"cache_creation_input_tokens\":9}}".getBytes(StandardCharsets.UTF_8), TokenUsage.Convention.ANTHROPIC_MESSAGES);
        assertEquals(3, anthropic.cacheRead());
        assertEquals(9, anthropic.cacheWrite());
        assertNull(anthropic.reasoning());
    }

    @Test
    void deepSeekCacheUsageIsValidatedRatherThanGuessed() throws Exception {
        var valid = TokenUsage.parse("{\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2,\"prompt_cache_hit_tokens\":4,\"prompt_cache_miss_tokens\":6}}".getBytes(StandardCharsets.UTF_8));
        assertEquals(4, valid.cacheRead()); assertEquals(6, valid.cacheMiss());
        var conflict = TokenUsage.parse("{\"usage\":{\"prompt_tokens\":10,\"prompt_cache_hit_tokens\":4,\"prompt_cache_miss_tokens\":7}}".getBytes(StandardCharsets.UTF_8));
        assertNull(conflict.cacheRead()); assertNull(conflict.cacheMiss());
        var missing = TokenUsage.parse("{\"usage\":{\"prompt_tokens\":10}}".getBytes(StandardCharsets.UTF_8));
        assertNull(missing.cacheRead()); assertNull(missing.cacheMiss());
    }

    @Test
    void realModeCannotStartOrReadCredentials() {
        var pending = new ExperimentSecurityPolicy(ExperimentSecurityPolicy.Mode.REAL, false, ExperimentSecurityPolicy.SnapshotPolicy.REDACTED, "NONEXISTENT_TEST_KEY");
        assertThrows(IllegalStateException.class, pending::validate);
        var approved = new ExperimentSecurityPolicy(ExperimentSecurityPolicy.Mode.REAL, true, ExperimentSecurityPolicy.SnapshotPolicy.REDACTED, "NONEXISTENT_TEST_KEY");
        assertThrows(IllegalStateException.class, approved::validate);
    }

    @Test
    void missingGoldCannotBeReportedAsPass(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var cases = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(java.nio.file.Path.of("evaluation/cases.json").toFile());
        ((com.fasterxml.jackson.databind.node.ObjectNode) cases.path("cases").get(0)).remove("gold");
        var path = root.resolve("cases.json"); mapper.writeValue(path.toFile(), cases);
        var trial = new ExperimentRunner.TrialResult("one", "COMPLETED", "A", "shop-count", "店铺总数是 30 家。", 1, null, null, null, null, List.of());
        var result = new V1AssertionAdapter().evaluate(List.of(trial), path);
        assertEquals("PASSED", result.get(0).path("v1Status").asText());
        assertEquals("UNKNOWN", result.get(0).path("status").asText());
    }
}
