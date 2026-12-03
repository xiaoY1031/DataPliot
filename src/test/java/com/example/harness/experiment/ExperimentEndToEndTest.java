package com.example.harness.experiment;

import com.example.harness.skill.SkillLoader;
import com.example.harness.tool.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ExperimentEndToEndTest {
    @Test
    void realProductionSchemasAndPermissionsAreConsistent() throws Exception {
        var mapper = new ObjectMapper();
        var registry = ExperimentCli.productionDefinitions(mapper, new SkillLoader("skills"));
        var definitions = registry.listDefinitions();
        assertEquals(6, definitions.size());
        for (String group : List.of("A", "B", "C", "D")) {
            var scope = new ScopedToolSet(registry, AgentExecutionProfile.forGroup(group));
            var after = scope.definitions(scope.snapshot(Set.of("database-exploration")));
            for (var original : definitions) if (AgentExecutionProfile.DATABASE_TOOLS.contains(original.name())) {
                assertEquals(original, after.stream().filter(d -> d.name().equals(original.name())).findFirst().orElseThrow());
                assertEquals(32, java.security.MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(original)).length);
            }
            boolean present = scope.snapshot(Set.of()).contains("load_skill");
            assertEquals(!group.equals("A"), present);
            if (group.equals("D")) {
                assertEquals(Set.of("load_skill"), scope.snapshot(Set.of()));
                var executor = new ExperimentToolExecutor(new ToolExecutor(registry, mapper));
                for (String name : AgentExecutionProfile.DATABASE_TOOLS) assertEquals("TOOL_NOT_AUTHORIZED", executor.execute(scope.snapshot(Set.of()), "x", name, "{}").errorCode());
            }
        }
        var b = new ScopedToolSet(registry, AgentExecutionProfile.forGroup("B"));
        var c = new ScopedToolSet(registry, AgentExecutionProfile.forGroup("C"));
        assertEquals(b.definitions(b.snapshot(Set.of())), c.definitions(c.snapshot(Set.of("database-exploration"))));
    }

    @Test
    void fullMockPilotPersistsAndResumes(@TempDir Path root) throws Exception {
        String[] args = {"--mode=mock", "--run-id=pilot", "--output=" + root, "--seed=42"};
        ExperimentCli.main(args);
        Path run = root.resolve("pilot");
        assertTrue(Files.exists(run.resolve("manifest.json")));
        assertTrue(Files.exists(run.resolve("summary.json")));
        assertTrue(Files.readString(run.resolve("report.md")).contains("GOLD_PENDING"));
        try (var trials = Files.list(run.resolve("trials"))) { assertEquals(40, trials.filter(p -> p.toString().endsWith(".json")).count()); }
        try (var snapshots = Files.walk(run.resolve("snapshots"))) { assertEquals(100, snapshots.filter(p -> p.toString().endsWith("-request.json")).count()); }
        var mapper = new ObjectMapper();
        var manifest = mapper.readTree(run.resolve("manifest.json").toFile());
        String progressiveId = null, preloadedId = null;
        for (var t : manifest.path("schedule")) {
            if (progressiveId == null && t.path("group").asText().equals("D")) progressiveId = t.path("trialId").asText();
            if (preloadedId == null && t.path("group").asText().equals("C")) preloadedId = t.path("trialId").asText();
        }
        var events = mapper.readTree(run.resolve("snapshots").resolve(progressiveId).resolve("skill-events.json").toFile());
        assertTrue(events.toString().contains("\"LOADED\""));
        assertTrue(events.toString().contains("\"DISCLOSED_IN_REQUEST\""));
        assertTrue(mapper.readTree(run.resolve("snapshots").resolve(preloadedId).resolve("skill-events.json").toFile()).toString().contains("\"PRELOADED\""));
        var usage = mapper.readTree(run.resolve("snapshots").resolve(progressiveId).resolve("token-usage.json").toFile());
        assertEquals(30, usage.path("promptTokens").asInt());
        assertTrue(usage.path("cacheWriteTokens").isNull());
        Path first;
        try (var trials = Files.list(run.resolve("trials"))) { first = trials.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow(); }
        byte[] before = Files.readAllBytes(first);
        ExperimentCli.main(args);
        assertArrayEquals(before, Files.readAllBytes(first));
    }

    @Test
    void dryRunAndFiltersDoNotEnableRealTraffic(@TempDir Path root) throws Exception {
        ExperimentCli.main(new String[]{"--mode=mock", "--run-id=preview", "--output=" + root,
                "--groups=D", "--cases=shop-count", "--repeats=1", "--dry-run=true"});
        assertFalse(Files.exists(root.resolve("preview")));
        assertThrows(IllegalArgumentException.class, () -> ExperimentCli.main(new String[]{"--mode=real", "--output=" + root}));
        ExperimentCli.main(new String[]{"--mode=mock", "--run-id=selected", "--output=" + root,
                "--groups=D", "--cases=shop-count", "--repeats=1"});
        try (var trials = Files.list(root.resolve("selected/trials"))) {
            assertEquals(1, trials.filter(p -> p.toString().endsWith(".json")).count());
        }
    }

    @Test
    void interruptedStagesRemainUncertainAndSnapshotsSurvive(@TempDir Path root) throws Exception {
        var store = new ExperimentResultStore(root, new ObjectMapper());
        assertEquals(ExperimentResultStore.State.NOT_STARTED, store.state("a"));
        store.markStarted("a");
        assertEquals(ExperimentResultStore.State.UNCERTAIN, store.state("a"));
        Path request = root.resolve("snapshots/a/llm-1-request.json");
        store.writeAtomic(request, "{\"synthetic\":true}".getBytes());
        assertEquals(ExperimentResultStore.State.UNCERTAIN, store.state("a"));
        Path response = root.resolve("snapshots/a/llm-1-response.json");
        store.writeAtomic(response, "{}".getBytes());
        assertEquals(ExperimentResultStore.State.UNCERTAIN, store.state("a"));
        store.complete("a", Map.of("trialId", "a", "status", "COMPLETED"));
        assertEquals(ExperimentResultStore.State.COMPLETED, store.state("a"));
        assertTrue(Files.exists(request)); assertTrue(Files.exists(response));
        Files.writeString(root.resolve("trials/a.json"), "{\"trialId\":\"a\",\"status\":\"COMPLETED\"} ");
        assertEquals(ExperimentResultStore.State.INVALID, store.state("a"));
    }
}
