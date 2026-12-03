package com.example.harness.experiment;

/** Real payloads require an approved storage policy before any credential is read or request is made. */
public record ExperimentSecurityPolicy(Mode mode, boolean authorized, SnapshotPolicy snapshots, String apiKeyEnvironmentVariable) {
    public enum Mode { MOCK, REAL }
    public enum SnapshotPolicy { SYNTHETIC_RAW, REDACTED, APPROVED_ENCRYPTED_RAW }
    public void validate() {
        if (mode == null || snapshots == null) throw new IllegalArgumentException("Mode and snapshot policy are required");
        if (mode == Mode.MOCK && snapshots != SnapshotPolicy.SYNTHETIC_RAW) throw new IllegalArgumentException("Mock requires synthetic snapshot policy");
        if (mode == Mode.REAL) {
            if (!authorized) throw new IllegalStateException("Real execution requires explicit authorization");
            if (snapshots == SnapshotPolicy.SYNTHETIC_RAW) throw new IllegalArgumentException("Real content cannot use synthetic storage");
            if (apiKeyEnvironmentVariable == null || !apiKeyEnvironmentVariable.matches("[A-Z][A-Z0-9_]*")) throw new IllegalArgumentException("API key environment variable name required");
            throw new IllegalStateException("Real transport and protected storage are not implemented");
        }
    }
}
