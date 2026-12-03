package com.example.harness.experiment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.*;

/** Human decisions are immutable individual records. The original trial and snapshots are never modified. */
public final class UncertainTrialManager {
    private final Path run;
    private final ObjectMapper mapper;
    private final ExperimentResultStore store;
    public UncertainTrialManager(Path run, ObjectMapper mapper) { this.run = run; this.mapper = mapper; this.store = new ExperimentResultStore(run, mapper); }

    public JsonNode manifest() throws IOException {
        Path file = run.resolve("manifest.json");
        if (Files.exists(run.resolve("manifest.json.sha256")) && !store.verifyChecked(file)) throw new IOException("Manifest checksum mismatch");
        return mapper.readTree(file.toFile());
    }

    public List<Map<String, Object>> list() throws IOException {
        var manifest = manifest();
        List<Map<String, Object>> result = new ArrayList<>();
        for (var trial : manifest.path("schedule")) {
            String id = trial.path("trialId").asText();
            if (store.state(id) == ExperimentResultStore.State.UNCERTAIN && decisions(id).isEmpty()) result.add(detail(id));
        }
        return result;
    }

    public Map<String, Object> detail(String id) throws IOException {
        JsonNode manifest = manifest();
        JsonNode spec = null;
        for (var trial : manifest.path("schedule")) if (id.equals(trial.path("trialId").asText())) spec = trial;
        if (spec == null) throw new IllegalArgumentException("Trial not in manifest");
        Path snapshots = run.resolve("snapshots").resolve(id);
        List<Map<String, Object>> evidence = new ArrayList<>();
        if (Files.isDirectory(snapshots)) try (var paths = Files.walk(snapshots)) {
            for (Path p : paths.filter(Files::isRegularFile).filter(p -> !p.toString().endsWith(".sha256")).sorted().toList()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("path", run.relativize(p).toString());
                item.put("checksumValid", Files.exists(p.resolveSibling(p.getFileName() + ".sha256")) ? store.verifyChecked(p) : null);
                evidence.add(item);
            }
        }
        long requests = evidence.stream().filter(e -> e.get("path").toString().endsWith("-request.json")).count();
        long responses = evidence.stream().filter(e -> e.get("path").toString().endsWith("-response.json")).count();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runId", manifest.path("runId").asText()); out.put("trialId", id); out.put("caseId", spec.path("caseId").asText());
        out.put("group", spec.path("group").asText()); out.put("state", store.state(id).name());
        out.put("lastObservedStage", requests > responses ? "REQUEST_PREPARED_OR_SENT" : responses > 0 ? "RESPONSE_RECORDED" : "STARTED_OR_UNKNOWN");
        out.put("requestSnapshots", requests); out.put("sentRequests", null);
        out.put("uncertainReason", "Request snapshot is recorded before transport; actual sending and completion cannot always be determined");
        out.put("manifest", manifest); out.put("evidence", evidence); out.put("decisions", decisions(id));
        return out;
    }

    public Map<String, Object> decide(String id, String action, String reason, boolean confirmDuplicateCost) throws IOException {
        if (!List.of("ABANDON", "RETRY_NEW_ATTEMPT").contains(action)) throw new IllegalArgumentException("Invalid action");
        if (reason == null || reason.isBlank()) throw new IllegalArgumentException("Reason is required");
        if (action.equals("RETRY_NEW_ATTEMPT") && !confirmDuplicateCost) throw new IllegalArgumentException("Explicit duplicate API cost confirmation is required");
        Path audit = run.resolve("audit"); Files.createDirectories(audit);
        try (FileChannel channel = FileChannel.open(audit.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var ignored = channel.lock()) {
            var details = detail(id);
            if (store.state(id) != ExperimentResultStore.State.UNCERTAIN || !decisions(id).isEmpty()) throw new IllegalStateException("Trial is not an unresolved uncertain trial");
            String eventId = UUID.randomUUID().toString();
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("eventId", eventId); event.put("runId", details.get("runId")); event.put("trialId", id);
            event.put("caseId", details.get("caseId")); event.put("group", details.get("group")); event.put("action", action);
            event.put("reason", reason); event.put("timestamp", Instant.now().toString());
            event.put("duplicateCostConfirmed", confirmDuplicateCost);
            event.put("attemptId", action.equals("RETRY_NEW_ATTEMPT") ? UUID.randomUUID().toString() : null);
            event.put("attemptStatus", action.equals("RETRY_NEW_ATTEMPT") ? "CREATED_NOT_EXECUTED" : null);
            Path target = audit.resolve(eventId + ".json");
            store.writeChecked(target, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(event));
            return event;
        }
    }

    public List<JsonNode> decisions(String trialId) throws IOException {
        Path audit = run.resolve("audit");
        if (!Files.isDirectory(audit)) return List.of();
        List<JsonNode> records = new ArrayList<>();
        try (var files = Files.list(audit)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".json")).sorted().toList()) {
                if (!store.verifyChecked(p)) throw new IOException("Audit checksum mismatch");
                var item = mapper.readTree(p.toFile());
                if (trialId.equals(item.path("trialId").asText())) records.add(item);
            }
        }
        return List.copyOf(records);
    }

    /** Summarizes original trials only; a retry record is not a successful result. */
    public Map<String, Map<String, Long>> summary() throws IOException {
        Map<String, String> v1 = new HashMap<>();
        Path assertions = run.resolve("v1-assertions.json");
        if (Files.exists(assertions)) {
            if (Files.exists(assertions.resolveSibling("v1-assertions.json.sha256")) && !store.verifyChecked(assertions)) throw new IOException("Assertion checksum mismatch");
            for (var item : mapper.readTree(assertions.toFile())) v1.put(item.path("trialId").asText(), item.path("status").asText());
        }
        Map<String, Map<String, Long>> result = new TreeMap<>();
        for (var trial : manifest().path("schedule")) {
            String id = trial.path("trialId").asText();
            String group = trial.path("group").asText() + "/" + trial.path("caseId").asText();
            var counts = result.computeIfAbsent(group, k -> { Map<String, Long> x = new LinkedHashMap<>(); for (String key : List.of("PASS", "FAIL", "UNKNOWN", "REVIEW_REQUIRED", "ABANDONED", "RETRY_PENDING", "RETRY_RUNNING", "RETRY_COMPLETED", "RETRY_FAILED", "RETRY_UNCERTAIN", "RETRY_ABANDONED")) x.put(key, 0L); return x; });
            var state = store.state(id); var actions = decisions(id);
            String status;
            if (!actions.isEmpty() && actions.get(0).path("action").asText().equals("ABANDON")) status = "ABANDONED";
            else if (!actions.isEmpty() && actions.get(0).path("action").asText().equals("RETRY_NEW_ATTEMPT")) {
                String attemptStatus = new AttemptManager(run, mapper).status(actions.get(0).path("attemptId").asText());
                status = attemptStatus.equals("CREATED_NOT_EXECUTED") ? "RETRY_PENDING" : "RETRY_" + attemptStatus;
            }
            else if (state != ExperimentResultStore.State.COMPLETED) status = "UNKNOWN";
            else status = switch (v1.getOrDefault(id, "UNKNOWN")) {
                case "PASSED" -> "PASS"; case "FAILED" -> "FAIL"; case "NEEDS_MANUAL_REVIEW" -> "REVIEW_REQUIRED"; default -> "UNKNOWN";
            };
            counts.put(status, counts.get(status) + 1);
        }
        return result;
    }
}
