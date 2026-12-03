package com.example.harness.experiment.security;

import com.example.harness.experiment.ExperimentResultStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;

/** Stores an encrypted, explicitly classified synthetic/redacted payload without HTTP headers. */
public final class ProtectedSnapshotStore {
    public enum Classification { SYNTHETIC, REDACTED }
    private final ExperimentResultStore store;
    private final SnapshotCipher cipher;
    public ProtectedSnapshotStore(ExperimentResultStore store, byte[] key) {
        this.store = store; this.cipher = new SnapshotCipher(key);
    }
    public void write(String name, byte[] payload, Classification classification) throws IOException, GeneralSecurityException {
        if (name == null || !name.matches("[a-zA-Z0-9-]+") || classification == null) throw new IllegalArgumentException("Invalid snapshot metadata");
        byte[] aad = (name + ":" + classification.name()).getBytes(StandardCharsets.UTF_8);
        store.writeChecked(path(name, classification), cipher.encrypt(payload, aad));
    }
    public byte[] read(String name, Classification classification) throws IOException, GeneralSecurityException {
        Path path = path(name, classification);
        if (!store.verifyChecked(path)) throw new IOException("Snapshot checksum mismatch");
        return cipher.decrypt(java.nio.file.Files.readAllBytes(path), (name + ":" + classification.name()).getBytes(StandardCharsets.UTF_8));
    }
    private Path path(String name, Classification classification) {
        if (name == null || !name.matches("[a-zA-Z0-9-]+") || classification == null) throw new IllegalArgumentException("Invalid snapshot metadata");
        return store.directory().resolve("protected").resolve(name + "-" + classification.name().toLowerCase(java.util.Locale.ROOT) + ".gcm");
    }
}
