package com.example.harness.experiment;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class ComparisonMockTest {
    @Test void executesAndResumesTheActualThirtyTrialPlan(@TempDir Path root) throws Exception {
        var output = root.resolve("comparison");
        ComparisonMockCli.run(output, 42);
        var mapper = new ObjectMapper();
        var summary = mapper.readTree(output.resolve("summary.json").toFile());
        assertEquals(30, summary.path("completed").asInt());
        assertEquals(30, summary.path("reviewRequired").asInt());
        assertEquals(20, summary.path("correctionTriggered").asInt());
        assertEquals(20, summary.path("correctionSqlSucceeded").asInt());
        assertEquals(100, summary.path("requests").asInt());
        assertEquals(summary.path("requests"), summary.path("budgetRequests"));
        ComparisonMockCli.run(output, 42);
        assertEquals(summary, mapper.readTree(output.resolve("summary.json").toFile()));
        assertThrows(IllegalStateException.class, () -> ComparisonMockCli.run(output, 43));
    }
}
