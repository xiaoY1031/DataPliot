package com.example.harness.experiment;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class UncertainTrialManagerTest {
    @Test
    void reportDistinguishesPassFailUnknownAndAbandoned(@TempDir Path root) throws Exception {
        var mapper = new ObjectMapper(); var store = new ExperimentResultStore(root, mapper);
        store.writeChecked(root.resolve("manifest.json"), mapper.writeValueAsBytes(Map.of("runId", "run", "schedule", List.of(
                Map.of("trialId", "pass", "caseId", "shop-count", "group", "A"),
                Map.of("trialId", "fail", "caseId", "shop-count", "group", "A"),
                Map.of("trialId", "unknown", "caseId", "shop-count", "group", "A"),
                Map.of("trialId", "abandon", "caseId", "shop-count", "group", "A")))));
        for (String id : List.of("pass", "fail")) { store.markStarted(id); store.complete(id, Map.of("trialId", id, "status", "COMPLETED")); }
        store.markStarted("unknown"); store.markStarted("abandon");
        store.writeChecked(root.resolve("v1-assertions.json"), mapper.writeValueAsBytes(List.of(Map.of("trialId", "pass", "status", "PASSED"), Map.of("trialId", "fail", "status", "FAILED"))));
        var manager = new UncertainTrialManager(root, mapper); manager.decide("abandon", "ABANDON", "test", false);
        var counts = manager.summary().get("A/shop-count");
        assertEquals(1L, counts.get("PASS")); assertEquals(1L, counts.get("FAIL"));
        assertEquals(1L, counts.get("UNKNOWN")); assertEquals(1L, counts.get("ABANDONED"));
    }

    @Test
    void explicitDecisionsPreserveEvidenceAndRemainAuditable(@TempDir Path root) throws Exception {
        var mapper = new ObjectMapper(); var store = new ExperimentResultStore(root, mapper);
        store.writeChecked(root.resolve("manifest.json"), mapper.writeValueAsBytes(Map.of("runId", "run", "schedule", List.of(
                Map.of("trialId", "one", "caseId", "shop-count", "group", "A"),
                Map.of("trialId", "two", "caseId", "shop-count", "group", "B")))));
        store.markStarted("one"); store.markStarted("two");
        Path request = root.resolve("snapshots/two/llm-1-request.json");
        byte[] original = "{\"synthetic\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        store.writeChecked(request, original);
        var manager = new UncertainTrialManager(root, mapper);
        assertEquals(2, manager.list().size());
        assertEquals(1L, manager.detail("two").get("requestSnapshots"));
        assertNull(manager.detail("two").get("sentRequests"));
        assertThrows(IllegalArgumentException.class, () -> manager.decide("two", "RETRY_NEW_ATTEMPT", "retry test", false));
        var abandon = manager.decide("one", "ABANDON", "incomplete", false);
        assertEquals("ABANDON", abandon.get("action"));
        var retry = manager.decide("two", "RETRY_NEW_ATTEMPT", "retry test", true);
        assertNotNull(retry.get("attemptId"));
        assertEquals("CREATED_NOT_EXECUTED", retry.get("attemptStatus"));
        assertArrayEquals(original, Files.readAllBytes(request));
        assertEquals(0, new UncertainTrialManager(root, mapper).list().size());
        assertEquals(1, new UncertainTrialManager(root, mapper).decisions("one").size());
        assertEquals(1, new UncertainTrialManager(root, mapper).decisions("two").size());
        assertEquals(1L, manager.summary().get("A/shop-count").get("ABANDONED"));
        assertEquals(0L, manager.summary().get("A/shop-count").get("PASS"));
        assertEquals(1L, manager.summary().get("B/shop-count").get("RETRY_PENDING"));
        assertEquals(ExperimentResultStore.State.UNCERTAIN, store.state("one"));
        new ExperimentRunner().execute(List.of(new ExperimentRunner.TrialSpec("one", "shop-count", 1, "A")), store, trial -> { throw new AssertionError("Abandoned trial was executed"); });
        assertThrows(IllegalStateException.class, () -> manager.decide("one", "ABANDON", "again", false));
        assertThrows(IllegalStateException.class, () -> new ExperimentRunner().execute(List.of(new ExperimentRunner.TrialSpec("two", "shop-count", 1, "B")), store, trial -> { throw new AssertionError(); }));
    }
}
