package com.example.harness.experiment;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;

/** Fixed paired blocks; comparison conditions never alter the original group definitions. */
public final class ComparisonSchedule {
    public record Trial(String id, int phase, String caseId, int repeat, String toolPolicy, String answerPolicy, String jdbcPolicy) { }

    public List<Trial> create(String runId, long seed) {
        if (runId == null || !runId.matches("[A-Za-z0-9-]+")) throw new IllegalArgumentException("Invalid run ID");
        var random = new Random(seed);
        var trials = new ArrayList<Trial>();
        for (int phase = 1; phase <= 2; phase++) {
            var cases = phase == 1 ? List.of("shop-count", "order-status-october-2026") : List.of("order-status-october-2026");
            for (int repeat = 1; repeat <= 5; repeat++) for (String caseId : cases) {
                var conditions = new ArrayList<>(List.of("BASELINE", "IMPROVED"));
                Collections.shuffle(conditions, random);
                for (String condition : conditions) {
                    String tool = phase == 1 ? condition : "IMPROVED";
                    String answer = phase == 1 ? "BASELINE" : condition;
                    String key = runId + "\n" + phase + "\n" + caseId + "\n" + repeat + "\n" + condition;
                    trials.add(new Trial(UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString(), phase, caseId, repeat, tool, answer, "ORIGINAL"));
                }
            }
        }
        return List.copyOf(trials);
    }
}
