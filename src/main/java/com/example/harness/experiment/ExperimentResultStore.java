package com.example.harness.experiment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Trial writes are atomic; a pre-existing started marker means execution may have been sent. */
public final class ExperimentResultStore {
    private final Path directory;
    private final ObjectMapper mapper;
    private final com.example.harness.experiment.security.SnapshotCipher cipher;
    public ExperimentResultStore(Path directory, ObjectMapper mapper) { this.directory = directory; this.mapper = mapper; this.cipher = null; }
    public ExperimentResultStore(Path directory, ObjectMapper mapper, byte[] encryptionKey) {
        this.directory = directory; this.mapper = mapper;
        this.cipher = new com.example.harness.experiment.security.SnapshotCipher(encryptionKey);
    }

    public void markStarted(String trialId) throws IOException {
        Path marker = file(trialId, ".started");
        Files.createDirectories(marker.getParent());
        byte[] markerBytes = "UNCERTAIN_IF_INTERRUPTED".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (var channel = java.nio.channels.FileChannel.open(marker, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)) {
            var buffer = java.nio.ByteBuffer.wrap(markerBytes);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
    }

    public void complete(String trialId, Object result) throws IOException {
        Path target = file(trialId, ".json");
        byte[] bytes = protect(target, mapper.writeValueAsBytes(result));
        writeAtomic(file(trialId, ".sha256"), sha256(bytes).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        writeAtomic(target, bytes);
        Files.deleteIfExists(file(trialId, ".started"));
    }

    public void writeAtomic(Path target, byte[] bytes) throws IOException {
        if (!target.toAbsolutePath().normalize().startsWith(directory.toAbsolutePath().normalize())) throw new IOException("Path outside experiment directory");
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempFile(target.getParent(), "trial-", ".tmp");
        try {
            try (var channel = java.nio.channels.FileChannel.open(temp, java.nio.file.StandardOpenOption.WRITE)) {
                var buffer = java.nio.ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try { Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException e) { throw new IOException("Atomic trial commit unavailable", e); }
        } finally { Files.deleteIfExists(temp); }
    }

    public Path directory() { return directory; }
    public boolean isProtected() { return cipher != null; }

    public void appendSkillEvent(String trialId, int sequence, Object event) throws IOException {
        file(trialId, ".json");
        if (sequence < 1) throw new IllegalArgumentException("Invalid event sequence");
        Path target = directory.resolve("snapshots").resolve(trialId).resolve("events").resolve(String.format("%06d.json", sequence));
        if (Files.exists(target) || Files.exists(target.resolveSibling(target.getFileName() + ".sha256"))) throw new IOException("Skill event sequence already exists");
        String id = java.util.UUID.nameUUIDFromBytes((trialId + ":" + sequence).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        writeSensitiveChecked(target, mapper.writeValueAsBytes(java.util.Map.of("eventId", id, "sequence", sequence, "event", event)));
    }

    public java.util.List<JsonNode> readSkillEvents(String trialId) throws IOException {
        file(trialId, ".json");
        Path events = directory.resolve("snapshots").resolve(trialId).resolve("events");
        if (!Files.exists(events)) return java.util.List.of();
        var result = new java.util.ArrayList<JsonNode>();
        try (var files = Files.list(events)) {
            for (Path path : files.filter(p -> p.getFileName().toString().endsWith(".json")).sorted().toList()) {
                if (!verifyChecked(path)) throw new IOException("Skill event checksum mismatch");
                JsonNode event = mapper.readTree(readSensitive(path));
                if (event.path("sequence").asInt() != result.size() + 1) throw new IOException("Skill event sequence gap");
                String expectedId = java.util.UUID.nameUUIDFromBytes((trialId + ":" + (result.size() + 1)).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
                if (!expectedId.equals(event.path("eventId").asText())) throw new IOException("Skill event ID mismatch");
                result.add(event);
            }
        }
        return java.util.List.copyOf(result);
    }

    public void writeChecked(Path target, byte[] bytes) throws IOException {
        writeAtomic(target.resolveSibling(target.getFileName() + ".sha256"), sha256(bytes).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        writeAtomic(target, bytes);
    }

    /** Encrypts before any file is created. The checksum covers the ciphertext. */
    public void writeSensitiveChecked(Path target, byte[] bytes) throws IOException {
        writeChecked(target, protect(target, bytes));
    }

    public byte[] readSensitive(Path target) throws IOException {
        byte[] bytes = Files.readAllBytes(target);
        if (cipher == null) return bytes;
        try { return cipher.decrypt(bytes, associatedData(target)); }
        catch (java.security.GeneralSecurityException e) { throw new IOException("Protected experiment data authentication failed", e); }
    }

    public JsonNode readCompleted(String trialId) throws IOException {
        if (state(trialId) != State.COMPLETED) throw new IOException("Trial is not complete and verified");
        return mapper.readTree(readSensitive(file(trialId, ".json")));
    }

    private byte[] protect(Path target, byte[] bytes) throws IOException {
        if (cipher == null) return bytes;
        try { return cipher.encrypt(bytes, associatedData(target)); }
        catch (java.security.GeneralSecurityException e) { throw new IOException("Cannot encrypt experiment data", e); }
    }

    private byte[] associatedData(Path target) throws IOException {
        Path root = directory.toAbsolutePath().normalize();
        Path path = target.toAbsolutePath().normalize();
        if (!path.startsWith(root)) throw new IOException("Path outside experiment directory");
        return root.relativize(path).toString().replace('\\', '/').getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    public boolean verifyChecked(Path target) throws IOException {
        Path digest = target.resolveSibling(target.getFileName() + ".sha256");
        return Files.isRegularFile(target) && Files.isRegularFile(digest)
                && sha256(Files.readAllBytes(target)).equals(Files.readString(digest).trim());
    }

    public State state(String trialId) throws IOException {
        Path target = file(trialId, ".json");
        if (Files.exists(target)) {
            Path checksum = file(trialId, ".sha256");
            if (!Files.exists(checksum)) return State.INVALID;
            byte[] bytes = Files.readAllBytes(target);
            if (!sha256(bytes).equals(Files.readString(checksum).trim())) return State.INVALID;
            JsonNode result;
            try { result = mapper.readTree(cipher == null ? bytes : readSensitive(target)); }
            catch (com.fasterxml.jackson.core.JsonProcessingException e) { return State.INVALID; }
            if (result != null && trialId.equals(result.path("trialId").asText())
                    && "COMPLETED".equals(result.path("status").asText())) {
                if (result.path("toolEvents").isArray()) {
                    int lastRound = 0;
                    for (JsonNode event : result.path("toolEvents")) lastRound = Math.max(lastRound, event.path("round").asInt());
                    Path snapshots = directory.resolve("snapshots").resolve(trialId);
                    boolean protectedSmoke = false;
                    Path manifest = directory.resolve("manifest.json");
                    if (Files.exists(manifest)) protectedSmoke = mapper.readTree(manifest.toFile()).path("protection").path("snapshotKind").asText().equals("ENCRYPTED_REDACTED");
                    for (int i = 1; i <= lastRound + 1; i++) for (String kind : java.util.List.of("request", "response", "metadata")) {
                        Path snapshot = protectedSmoke ? directory.resolve("protected").resolve(trialId + "-llm-" + i + "-" + kind + "-redacted.gcm") : snapshots.resolve("llm-" + i + "-" + kind + ".json");
                        if (!Files.isRegularFile(snapshot)) return State.INVALID;
                        Path checksumFile = snapshot.resolveSibling(snapshot.getFileName() + ".sha256");
                        if (Files.exists(directory.resolve("manifest.json.sha256")) && !Files.exists(checksumFile)) return State.INVALID;
                        if (Files.exists(checksumFile) && !verifyChecked(snapshot)) return State.INVALID;
                    }
                    if (Files.exists(directory.resolve("manifest.json.sha256"))) {
                        for (String name : java.util.List.of("skill-events.json", "token-usage.json")) {
                            if (!verifyChecked(snapshots.resolve(name))) return State.INVALID;
                        }
                        if (Files.isDirectory(snapshots.resolve("events"))) {
                            var expected = mapper.valueToTree(readSkillEvents(trialId).stream().map(e -> e.path("event")).toList());
                            if (!expected.equals(mapper.readTree(readSensitive(snapshots.resolve("skill-events.json"))))) return State.INVALID;
                        }
                    }
                }
                return State.COMPLETED;
            }
            return State.INVALID;
        }
        return Files.exists(file(trialId, ".started")) ? State.UNCERTAIN : State.NOT_STARTED;
    }

    private String sha256(byte[] bytes) {
        try { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private Path file(String id, String suffix) {
        if (id == null || !id.matches("[a-zA-Z0-9-]+")) throw new IllegalArgumentException("Invalid trial ID");
        return directory.resolve("trials").resolve(id + suffix);
    }
    public enum State { NOT_STARTED, UNCERTAIN, COMPLETED, INVALID }
}
