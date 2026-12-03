package com.example.harness.experiment;

import com.example.harness.skill.SkillLoader;
import com.example.harness.tool.ToolExecutor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

/** Explicit, single-attempt execution. Only synthetic mock transport is implemented. */
public final class AttemptManager {
    private final Path run;
    private final ObjectMapper mapper;
    private final ExperimentResultStore parentStore;
    private final UncertainTrialManager trials;

    public AttemptManager(Path run, ObjectMapper mapper) {
        this.run = run; this.mapper = mapper; this.parentStore = new ExperimentResultStore(run, mapper);
        this.trials = new UncertainTrialManager(run, mapper);
    }

    public List<Map<String, Object>> list() throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        for (var spec : trials.manifest().path("schedule")) for (JsonNode action : trials.decisions(spec.path("trialId").asText())) {
            if ("RETRY_NEW_ATTEMPT".equals(action.path("action").asText())) out.add(detail(action.path("attemptId").asText()));
        }
        return out;
    }

    public Map<String, Object> detail(String id) throws IOException {
        JsonNode creation = creation(id);
        Path root = attemptRoot(id); var store = new ExperimentResultStore(root, mapper);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("attemptId", id); result.put("originalTrialId", creation.path("trialId").asText());
        result.put("runId", creation.path("runId").asText()); result.put("caseId", creation.path("caseId").asText());
        result.put("group", creation.path("group").asText()); result.put("status", status(id));
        result.put("creation", creation); result.put("directory", root.toString());
        result.put("result", store.state(id) == ExperimentResultStore.State.COMPLETED ? mapper.readTree(root.resolve("trials").resolve(id + ".json").toFile()) : null);
        result.put("audit", audit(id));
        return result;
    }

    public String status(String id) throws IOException {
        creation(id); Path root = attemptRoot(id);
        if (!Files.isDirectory(root)) return "CREATED_NOT_EXECUTED";
        var store = new ExperimentResultStore(root, mapper);
        if (Files.exists(root.resolve("abandoned.json"))) {
            if (!store.verifyChecked(root.resolve("abandoned.json"))) throw new IOException("Invalid abandonment record");
            return "ABANDONED";
        }
        var state = store.state(id);
        if (state == ExperimentResultStore.State.COMPLETED) {
            verifyCompleted(root, id, store);
            return "COMPLETED";
        }
        if (Files.exists(root.resolve("failed.json"))) {
            if (!store.verifyChecked(root.resolve("failed.json"))) throw new IOException("Invalid failure record");
            return "FAILED";
        }
        Path lock = root.resolve("execution.lock");
        if (Files.exists(lock)) try (var channel = FileChannel.open(lock, StandardOpenOption.WRITE)) {
            try (var acquired = channel.tryLock()) { if (acquired == null) return "RUNNING"; }
            catch (OverlappingFileLockException e) { return "RUNNING"; }
        }
        return "UNCERTAIN";
    }

    public Map<String, Object> execute(String id) throws Exception {
        JsonNode creation = creation(id); JsonNode manifest = trials.manifest();
        if (!"MOCK".equals(manifest.path("mode").asText())) throw new IllegalStateException("Only mock attempts are supported");
        if (!creation.path("duplicateCostConfirmed").asBoolean()) throw new IllegalStateException("Missing retry confirmation");
        verifyInputs(manifest);
        String original = creation.path("trialId").asText();
        if (parentStore.state(original) != ExperimentResultStore.State.UNCERTAIN) throw new IllegalStateException("Original trial is not uncertain");
        String group = creation.path("group").asText(); String caseId = creation.path("caseId").asText();
        int matches = 0;
        for (var trial : manifest.path("schedule")) if (original.equals(trial.path("trialId").asText())
                && group.equals(trial.path("group").asText()) && caseId.equals(trial.path("caseId").asText())) matches++;
        if (matches != 1 || !manifest.path("runId").asText().equals(creation.path("runId").asText())) throw new IllegalStateException("Attempt does not match manifest");
        AgentExecutionProfile.forGroup(group);
        String prompt = null;
        for (JsonNode c : mapper.readTree(Path.of("evaluation/cases.json").toFile()).path("cases")) if (caseId.equals(c.path("caseId").asText())) prompt = c.path("prompt").asText();
        if (prompt == null || prompt.isBlank()) throw new IllegalStateException("Case is unavailable");
        Path root = attemptRoot(id); Files.createDirectories(root.getParent());
        try { Files.createDirectory(root); } catch (FileAlreadyExistsException e) { throw new IllegalStateException("Attempt was already started or resolved", e); }
        try (var channel = FileChannel.open(root.resolve("execution.lock"), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
             var lock = channel.lock()) {
            var store = new ExperimentResultStore(root, mapper);
            store.markStarted(id);
            appendAudit(root, id, original, "RUNNING", null);
            ExperimentTestHook.pause("attempt-running");
            try {
                ExperimentTestHook.fail("attempt-fail");
                var loader = new SkillLoader("skills");
                var registry = ExperimentCli.syntheticRegistry(ExperimentCli.productionDefinitions(mapper, loader), loader);
                var executor = new ExperimentToolExecutor(new ToolExecutor(registry, mapper));
                String system = Files.readString(Path.of("src/main/resources/prompts/system.md"), StandardCharsets.UTF_8).trim();
                var result = ExperimentCli.runMockTrial(new ExperimentRunner.TrialSpec(id, caseId, 1, group), store, mapper, loader, registry, executor, system, prompt);
                appendAudit(root, id, original, "RESULT_READY", null);
                store.complete(id, result);
                appendAudit(root, id, original, "COMPLETED", null);
            } catch (Exception e) {
                boolean sentPossible = Files.isDirectory(root.resolve("snapshots").resolve(id));
                if (!sentPossible) store.writeChecked(root.resolve("failed.json"), mapper.writeValueAsBytes(Map.of("status", "FAILED", "errorType", e.getClass().getSimpleName())));
                appendAudit(root, id, original, sentPossible ? "UNCERTAIN" : "FAILED", e.getClass().getSimpleName());
                throw e;
            }
        }
        return detail(id);
    }

    public Map<String, Object> abandon(String id, String reason) throws IOException {
        JsonNode creation = creation(id);
        if (reason == null || reason.isBlank()) throw new IllegalArgumentException("Reason is required");
        Path root = attemptRoot(id); Files.createDirectories(root);
        try (var channel = FileChannel.open(root.resolve("execution.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            java.nio.channels.FileLock lock;
            try { lock = channel.tryLock(); } catch (OverlappingFileLockException e) { throw new IllegalStateException("Attempt is running", e); }
            if (lock == null) throw new IllegalStateException("Attempt is running");
            try (lock) {
                var store = new ExperimentResultStore(root, mapper);
                if (store.state(id) == ExperimentResultStore.State.COMPLETED || Files.exists(root.resolve("abandoned.json"))) throw new IllegalStateException("Attempt is already resolved");
                appendAudit(root, id, creation.path("trialId").asText(), "ABANDONED", reason);
                store.writeChecked(root.resolve("abandoned.json"), mapper.writeValueAsBytes(Map.of("status", "ABANDONED", "reason", reason)));
            }
        }
        return detail(id);
    }

    private JsonNode creation(String id) throws IOException {
        if (id == null || !id.matches("[a-zA-Z0-9-]+")) throw new IllegalArgumentException("Invalid attempt ID");
        JsonNode found = null;
        for (var spec : trials.manifest().path("schedule")) for (var event : trials.decisions(spec.path("trialId").asText())) {
            if (id.equals(event.path("attemptId").asText()) && "RETRY_NEW_ATTEMPT".equals(event.path("action").asText())) {
                if (found != null) throw new IOException("Duplicate attempt ID"); found = event;
            }
        }
        if (found == null) throw new IllegalArgumentException("Unknown attempt");
        return found;
    }

    private Path attemptRoot(String id) { return run.resolve("attempts").resolve(id); }

    private void verifyInputs(JsonNode manifest) throws Exception {
        JsonNode hashes = manifest.path("inputSha256");
        if (!hashes.isObject() || hashes.isEmpty()) throw new IllegalStateException("Manifest lacks input hashes");
        for (String path : List.of("evaluation/cases.json", "src/main/resources/prompts/system.md", "skills/database-exploration/SKILL.md", "skills/data-analysis/SKILL.md", "skills/report-generation/SKILL.md")) {
            String expected = hashes.path(path).asText();
            String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(Path.of(path))));
            if (expected.isBlank() || !expected.equals(actual)) throw new IllegalStateException("Experiment input changed: " + path);
        }
        var loader = new SkillLoader("skills");
        for (var def : ExperimentCli.productionDefinitions(mapper, loader).listDefinitions()) {
            var canonical = mapper.copy().enable(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
            String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.writeValueAsBytes(def)));
            if (!actual.equals(manifest.path("toolSchemaSha256").path(def.name()).asText())) throw new IllegalStateException("Tool schema changed: " + def.name());
        }
    }

    private void appendAudit(Path root, String id, String original, String action, String detail) throws IOException {
        Path target = root.resolve("audit").resolve(UUID.randomUUID() + ".json");
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("eventId", target.getFileName().toString().replace(".json", "")); event.put("attemptId", id); event.put("originalTrialId", original);
        event.put("action", action); event.put("timestamp", Instant.now().toString()); event.put("detail", detail);
        new ExperimentResultStore(root, mapper).writeChecked(target, mapper.writeValueAsBytes(event));
    }

    private List<JsonNode> audit(String id) throws IOException {
        Path dir = attemptRoot(id).resolve("audit"); if (!Files.isDirectory(dir)) return List.of();
        var store = new ExperimentResultStore(attemptRoot(id), mapper); List<JsonNode> records = new ArrayList<>();
        try (var files = Files.list(dir)) {
            for (Path path : files.filter(p -> p.toString().endsWith(".json")).sorted().toList()) {
                if (!store.verifyChecked(path)) throw new IOException("Attempt audit checksum mismatch"); records.add(mapper.readTree(path.toFile()));
            }
        }
        return records.stream().sorted(Comparator.comparing(e -> e.path("timestamp").asText())).toList();
    }

    private void verifyCompleted(Path root, String id, ExperimentResultStore store) throws IOException {
        var record = mapper.readTree(root.resolve("trials").resolve(id + ".json").toFile());
        int last = 0; for (var event : record.path("toolEvents")) last = Math.max(last, event.path("round").asInt());
        Path snapshots = root.resolve("snapshots").resolve(id);
        for (int i = 1; i <= last + 1; i++) for (String kind : List.of("request", "response", "metadata"))
            if (!store.verifyChecked(snapshots.resolve("llm-" + i + "-" + kind + ".json"))) throw new IOException("Attempt snapshot checksum mismatch");
        for (String name : List.of("skill-events.json", "token-usage.json")) if (!store.verifyChecked(snapshots.resolve(name))) throw new IOException("Attempt evidence checksum mismatch");
        store.readSkillEvents(id);
        if (audit(id).stream().noneMatch(event -> "COMPLETED".equals(event.path("action").asText()))) throw new IOException("Completed attempt audit is missing");
    }
}
