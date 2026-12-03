package com.example.harness.experiment;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class ProtectedResultStoreTest {
    @Test void diagnosticRetainsStageAndStackWithoutCredentials(@TempDir Path directory) throws Exception {
        byte[] key = new byte[32]; var mapper = new ObjectMapper();
        var store = new ExperimentResultStore(directory, mapper, key);
        ExperimentCli.recordTrialFailure(store, "trial-1", "BUDGET_RESERVATION", new IllegalStateException("Input token budget exhausted; api_key=synthetic-secret"), "synthetic-secret");
        Path file;
        try (var files = Files.list(directory.resolve("diagnostics"))) { file = files.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow(); }
        assertTrue(store.verifyChecked(file));
        assertFalse(new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.ISO_8859_1).contains("synthetic-secret"));
        var diagnostic = mapper.readTree(store.readSensitive(file));
        assertEquals("trial-1", diagnostic.path("trialId").asText());
        assertEquals("BUDGET_RESERVATION", diagnostic.path("stage").asText());
        assertTrue(diagnostic.path("message").asText().contains("Input token budget exhausted"));
        assertTrue(diagnostic.path("stackTrace").asText().contains("IllegalStateException"));
        assertFalse(diagnostic.toString().contains("synthetic-secret"));
    }
    @Test void trialAndEventsAreEncryptedAndAuthenticated(@TempDir Path directory) throws Exception {
        byte[] key = new byte[32]; java.util.Arrays.fill(key, (byte) 4);
        var mapper = new ObjectMapper();
        var store = new ExperimentResultStore(directory, mapper, key);
        store.appendSkillEvent("trial-1", 1, Map.of("sensitive", "event-secret"));
        store.complete("trial-1", Map.of("trialId", "trial-1", "status", "COMPLETED", "answer", "answer-secret"));
        assertEquals(ExperimentResultStore.State.COMPLETED, store.state("trial-1"));
        assertEquals("answer-secret", store.readCompleted("trial-1").path("answer").asText());
        assertEquals("event-secret", store.readSkillEvents("trial-1").get(0).path("event").path("sensitive").asText());
        assertFalse(new String(Files.readAllBytes(directory.resolve("trials/trial-1.json")), java.nio.charset.StandardCharsets.ISO_8859_1).contains("answer-secret"));
        assertFalse(new String(Files.readAllBytes(directory.resolve("snapshots/trial-1/events/000001.json")), java.nio.charset.StandardCharsets.ISO_8859_1).contains("event-secret"));
        byte[] wrong = new byte[32];
        var denied = new ExperimentResultStore(directory, mapper, wrong);
        assertThrows(java.io.IOException.class, () -> denied.state("trial-1"));
        assertThrows(java.io.IOException.class, () -> denied.readSkillEvents("trial-1"));
    }
}
