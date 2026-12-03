package com.example.harness.experiment;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ComparisonScheduleTest {
    @Test void realComparisonPreviewDoesNotRequireCredentials() {
        assertDoesNotThrow(() -> ExperimentCli.main(new String[]{"--mode=real", "--comparison=true", "--dry-run=true", "--run-id=comparison-preview", "--seed=42"}));
    }
    @Test void orderPoliciesMustBeSpecifiedTogetherBeforeCredentials() throws Exception {
        String[] partial = {"--mode=real", "--authorized=true", "--run-id=preview", "--diagnostic=true", "--groups=D", "--cases=order-status-october-2026", "--repeats=1", "--dry-run=true", "--answer-policy=v3"};
        assertThrows(IllegalArgumentException.class, () -> ExperimentCli.main(partial));
        for (String answer : new String[]{"original", "v3"}) for (String jdbc : new String[]{"original", "wall-time"}) {
            String[] valid = {"--mode=real", "--authorized=true", "--run-id=preview", "--diagnostic=true", "--groups=D", "--cases=order-status-october-2026", "--repeats=1", "--dry-run=true", "--answer-policy=" + answer, "--jdbc-policy=" + jdbc};
            assertDoesNotThrow(() -> ExperimentCli.main(valid));
        }
    }
    @Test void fixedBlocksAreReproducibleAndOnlyOneVariableChanges() {
        var schedule = new ComparisonSchedule();
        var trials = schedule.create("comparison", 42);
        assertEquals(trials, schedule.create("comparison", 42));
        assertEquals(30, trials.size());
        assertEquals(30, trials.stream().map(ComparisonSchedule.Trial::id).distinct().count());
        for (int i = 0; i < trials.size(); i += 2) {
            var a = trials.get(i); var b = trials.get(i + 1);
            assertEquals(a.phase(), b.phase()); assertEquals(a.caseId(), b.caseId()); assertEquals(a.repeat(), b.repeat());
            assertEquals(a.jdbcPolicy(), b.jdbcPolicy());
            if (a.phase() == 1) { assertEquals(a.answerPolicy(), b.answerPolicy()); assertNotEquals(a.toolPolicy(), b.toolPolicy()); }
            else { assertEquals(a.toolPolicy(), b.toolPolicy()); assertNotEquals(a.answerPolicy(), b.answerPolicy()); }
        }
        assertEquals(20, trials.stream().filter(t -> t.phase() == 1).count());
        assertEquals(10, trials.stream().filter(t -> t.phase() == 2).count());
    }
}
