package com.example.harness.experiment;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class V1CaseCoverageTest {
    @Test
    void allCasesHavePositiveAndNegativeFixturesUsingOriginalAssertions() throws Exception {
        var mapper = new ObjectMapper();
        var fixturePath = Path.of("evaluation/fixtures/v1-synthetic.json");
        var fixtures = mapper.readTree(fixturePath.toFile());
        var definition = java.nio.file.Files.readAllBytes(Path.of("evaluation/cases.json"));
        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(definition));
        assertEquals(mapper.readTree(definition).path("cases").size(), fixtures.size());
        var trials = new ArrayList<ExperimentRunner.TrialResult>();
        for (var fixture : fixtures) {
            assertEquals(hash, fixture.path("sourceSha256").asText());
            String id = fixture.path("caseId").asText();
            trials.add(new ExperimentRunner.TrialResult(id + "-positive", "COMPLETED", "A", id, fixture.path("positive").asText(), 1, null, null, null, null, List.of()));
            trials.add(new ExperimentRunner.TrialResult(id + "-negative", "COMPLETED", "A", id, fixture.path("negative").asText(), 1, null, null, null, null, List.of()));
        }
        var results = new V1AssertionAdapter().evaluate(trials);
        assertEquals(trials.size(), results.size());
        for (int i = 0; i < results.size(); i++) assertEquals(i % 2 == 0 ? "PASSED" : "FAILED", results.get(i).path("v1Status").asText(), trials.get(i).trialId());
        for (var fixture : fixtures) if (fixture.path("caseId").asText().equals("order-status-october-2026")) assertEquals("GOLD_PENDING", fixture.path("goldStatus").asText());
    }

    @Test
    void invokesOriginalAssertionsForEveryCaseWithoutClaimingGoldVerification() throws Exception {
        var mapper = new ObjectMapper();
        var cases = mapper.readTree(Path.of("evaluation/cases.json").toFile()).path("cases");
        var trials = new ArrayList<ExperimentRunner.TrialResult>();
        for (var c : cases) {
            assertTrue(c.hasNonNull("gold"), c.path("caseId").asText());
            assertTrue(c.path("assertions").isArray());
            trials.add(new ExperimentRunner.TrialResult(c.path("caseId").asText(), "COMPLETED", "A", c.path("caseId").asText(), "Synthetic fixture without answer evidence.", 1, null, null, null, null, List.of()));
        }
        var results = new V1AssertionAdapter().evaluate(trials);
        assertEquals(cases.size(), results.size());
        for (int i = 0; i < cases.size(); i++) {
            assertEquals(cases.get(i).path("assertions").size(), results.get(i).path("assertions").size());
            assertNotEquals("PASSED", results.get(i).path("status").asText());
        }
    }
}
