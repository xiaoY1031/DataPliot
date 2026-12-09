package com.example.harness.tool;

import com.example.harness.security.ArtifactAccessContext;
import com.example.harness.security.Principal;
import com.example.harness.security.SecurityAuditLogger;
import com.example.harness.security.SecurityContext;
import com.example.harness.task.TaskState;
import com.example.harness.task.TaskStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.example.harness.security.SecurityTestSupport.principal;

class ChartArtifactStoreTest {

    private final Path temporaryDirectory = Path.of(
            "target", "chart-artifact-test-" + UUID.randomUUID()).toAbsolutePath();

    @AfterEach
    void cleanup() throws Exception {
        if (!Files.exists(temporaryDirectory)) {
            return;
        }
        try (var paths = Files.walk(temporaryDirectory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void savesAndReadsArtifactByOpaqueId() throws Exception {
        ChartGenerationProperties properties = new ChartGenerationProperties();
        properties.setOutputDirectory(temporaryDirectory.toString());
        TaskStore tasks = new TaskStore();
        Principal principal = principal("artifact-owner");
        TaskState task = tasks.create(principal, "chart");
        ChartArtifactStore store = new ChartArtifactStore(properties, tasks, auditLogger());
        byte[] bytes = new byte[]{1, 2, 3};

        ChartArtifactStore.ChartArtifact artifact = store.save(
                context(principal, task.taskId(), "create-request"), bytes, 100, 50);

        assertTrue(artifact.id().matches("[0-9a-f-]{36}"));
        assertArrayEquals(bytes, store.read(
                artifact.id(), ArtifactAccessContext.authenticated(principal)).orElseThrow().bytes());
        assertTrue(store.read(
                "../secret", ArtifactAccessContext.authenticated(principal)).isEmpty());
    }

    @Test
    void cleanupNeverDeletesUnrelatedFilesFromConfiguredDirectory() throws Exception {
        Files.createDirectories(temporaryDirectory);
        Path unrelated = temporaryDirectory.resolve("business-report.txt");
        Files.writeString(unrelated, "keep");
        ChartGenerationProperties properties = new ChartGenerationProperties();
        properties.setOutputDirectory(temporaryDirectory.toString());
        properties.setRetentionHours(1);

        ChartArtifactStore store = new ChartArtifactStore(
                properties, new TaskStore(), auditLogger());
        store.cleanup();

        assertTrue(Files.exists(unrelated));
    }

    private SecurityContext context(Principal principal, String taskId, String requestId) {
        return new SecurityContext(
                principal, "generate_chart", "default", taskId, requestId);
    }

    private SecurityAuditLogger auditLogger() {
        return new SecurityAuditLogger() {
            @Override
            public void record(com.example.harness.security.SecurityAuditEvent event) {
            }

            @Override
            public void recordArtifact(
                    com.example.harness.security.ArtifactSecurityAuditEvent event) {
            }
        };
    }
}
