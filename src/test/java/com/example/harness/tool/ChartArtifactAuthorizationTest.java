package com.example.harness.tool;

import com.example.harness.security.ArtifactAccessContext;
import com.example.harness.security.ArtifactSecurityAuditEvent;
import com.example.harness.security.Principal;
import com.example.harness.security.SecurityAuditEvent;
import com.example.harness.security.SecurityAuditLogger;
import com.example.harness.security.SecurityAuditOutcome;
import com.example.harness.security.SecurityContext;
import com.example.harness.task.TaskState;
import com.example.harness.task.TaskStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.example.harness.security.SecurityTestSupport.principal;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ChartArtifactAuthorizationTest {

    private final Path temporaryDirectory = Path.of(
            "target", "chart-artifact-authorization-" + UUID.randomUUID()).toAbsolutePath();
    private final Path storageRoot = temporaryDirectory.resolve("artifacts");
    private final TaskStore taskStore = new TaskStore();
    private final RecordingAuditLogger auditLogger = new RecordingAuditLogger();
    private ChartArtifactStore store;

    @BeforeEach
    void setUp() {
        ChartGenerationProperties properties = new ChartGenerationProperties();
        properties.setOutputDirectory(storageRoot.toString());
        store = new ChartArtifactStore(properties, taskStore, auditLogger);
    }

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
    void bindsOwnerTaskAndRequestAndRejectsCrossPrincipalIdor() throws Exception {
        Fixture userA = fixture("artifact-user-a");
        Fixture userB = fixture("artifact-user-b");
        byte[] bytes = new byte[]{1, 2, 3, 4};

        ChartArtifactStore.ChartArtifact artifact = store.save(
                userA.context("create-a"), bytes, 100, 50);

        assertEquals(userA.principal().id(), artifact.principalId());
        assertEquals(userA.task().taskId(), artifact.taskId());
        assertEquals("create-a", artifact.requestId());
        assertArrayEquals(bytes, store.read(
                artifact.id(), ArtifactAccessContext.authenticated(userA.principal()))
                .orElseThrow().bytes());
        assertTrue(store.read(
                artifact.id(), ArtifactAccessContext.authenticated(userB.principal())).isEmpty());
        assertTrue(store.read(
                UUID.randomUUID().toString(),
                ArtifactAccessContext.authenticated(userA.principal())).isEmpty());
        assertTrue(store.read(
                "../" + artifact.id(),
                ArtifactAccessContext.authenticated(userA.principal())).isEmpty());

        ArtifactSecurityAuditEvent denied = auditLogger.events().stream()
                .filter(event -> ChartArtifactStore.ACCESS_DENIED.equals(event.errorCode()))
                .findFirst().orElseThrow();
        assertEquals(artifact.id(), denied.artifactId());
        assertEquals(userB.principal().id(), denied.principalId());
        assertEquals(userA.task().taskId(), denied.taskId());
        assertEquals(SecurityAuditOutcome.DENIED, denied.outcome());
    }

    @Test
    void rejectsMissingOrForeignCreationContext() {
        Fixture userA = fixture("artifact-context-a");
        Fixture userB = fixture("artifact-context-b");

        ChartArtifactStore.ArtifactStoreException missingPrincipal = assertThrows(
                ChartArtifactStore.ArtifactStoreException.class,
                () -> store.save(null, new byte[]{1}, 10, 10));
        assertEquals(ChartArtifactStore.CONTEXT_REQUIRED, missingPrincipal.errorCode());

        SecurityContext missingTask = mock(SecurityContext.class);
        when(missingTask.principal()).thenReturn(userA.principal());
        when(missingTask.taskId()).thenReturn(" ");
        when(missingTask.requestId()).thenReturn("request");
        ChartArtifactStore.ArtifactStoreException missingTaskFailure = assertThrows(
                ChartArtifactStore.ArtifactStoreException.class,
                () -> store.save(missingTask, new byte[]{1}, 10, 10));
        assertEquals(ChartArtifactStore.CONTEXT_REQUIRED, missingTaskFailure.errorCode());

        SecurityContext foreignTask = new SecurityContext(
                userA.principal(), "generate_chart", "default",
                userB.task().taskId(), "foreign-task-request");
        ChartArtifactStore.ArtifactStoreException foreignTaskFailure = assertThrows(
                ChartArtifactStore.ArtifactStoreException.class,
                () -> store.save(foreignTask, new byte[]{1}, 10, 10));
        assertEquals(ChartArtifactStore.TASK_ACCESS_DENIED, foreignTaskFailure.errorCode());
    }

    @Test
    void keepsRequestOwnershipSeparateAcrossCreations() throws Exception {
        Fixture fixture = fixture("artifact-request-owner");

        ChartArtifactStore.ChartArtifact first = store.save(
                fixture.context("request-one"), new byte[]{1}, 10, 10);
        ChartArtifactStore.ChartArtifact second = store.save(
                fixture.context("request-two"), new byte[]{2}, 10, 10);

        assertNotEquals(first.id(), second.id());
        assertEquals("request-one", first.requestId());
        assertEquals("request-two", second.requestId());
        assertArrayEquals(new byte[]{1}, store.read(
                first.id(), ArtifactAccessContext.authenticated(fixture.principal()))
                .orElseThrow().bytes());
        assertArrayEquals(new byte[]{2}, store.read(
                second.id(), ArtifactAccessContext.authenticated(fixture.principal()))
                .orElseThrow().bytes());
    }

    @Test
    void rejectsMissingOrTamperedBackingFile() throws Exception {
        Fixture fixture = fixture("artifact-file-owner");
        ChartArtifactStore.ChartArtifact missing = store.save(
                fixture.context("missing-file"), new byte[]{1, 2, 3}, 10, 10);
        Files.delete(storageRoot.resolve(missing.id() + ".png"));

        assertTrue(store.read(
                missing.id(), ArtifactAccessContext.authenticated(fixture.principal())).isEmpty());
        assertTrue(auditLogger.events().stream().anyMatch(event ->
                ChartArtifactStore.FILE_MISSING.equals(event.errorCode())));

        ChartArtifactStore.ChartArtifact tampered = store.save(
                fixture.context("tampered-file"), new byte[]{4, 5, 6}, 10, 10);
        Files.write(storageRoot.resolve(tampered.id() + ".png"), new byte[]{7, 8, 9});

        assertTrue(store.read(
                tampered.id(), ArtifactAccessContext.authenticated(fixture.principal())).isEmpty());
        assertTrue(auditLogger.events().stream().anyMatch(event ->
                ChartArtifactStore.CONTENT_MISMATCH.equals(event.errorCode())));
    }

    @Test
    void rejectsSymbolicLinkEscapeWhenSupported() throws Exception {
        Fixture fixture = fixture("artifact-link-owner");
        ChartArtifactStore.ChartArtifact artifact = store.save(
                fixture.context("link-file"), new byte[]{1, 2, 3}, 10, 10);
        Path artifactPath = storageRoot.resolve(artifact.id() + ".png");
        Path outside = temporaryDirectory.resolve("outside.png");
        Files.write(outside, new byte[]{9, 9, 9});
        Files.delete(artifactPath);
        try {
            Files.createSymbolicLink(artifactPath, outside);
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            Assumptions.assumeTrue(false, "当前文件系统不允许创建符号链接");
        }

        assertTrue(store.read(
                artifact.id(), ArtifactAccessContext.authenticated(fixture.principal())).isEmpty());
        assertTrue(Files.exists(outside));
        assertTrue(auditLogger.events().stream().anyMatch(event ->
                ChartArtifactStore.PATH_INVALID.equals(event.errorCode())));
    }

    @Test
    void failsClosedWhenAuditIsUnavailableWithoutDestroyingAuthorizedArtifact() throws Exception {
        Fixture fixture = fixture("artifact-audit-owner");
        auditLogger.failArtifactAudit().set(true);
        ChartArtifactStore.ArtifactStoreException createFailure = assertThrows(
                ChartArtifactStore.ArtifactStoreException.class,
                () -> store.save(
                        fixture.context("audit-create-failed"), new byte[]{8, 8, 8}, 10, 10));
        assertEquals(ChartArtifactStore.AUDIT_UNAVAILABLE, createFailure.errorCode());
        try (var files = Files.list(storageRoot)) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".png")));
        }

        auditLogger.failArtifactAudit().set(false);
        ChartArtifactStore.ChartArtifact artifact = store.save(
                fixture.context("audit-create"), new byte[]{1, 2, 3}, 10, 10);
        auditLogger.failArtifactAudit().set(true);

        assertTrue(store.read(
                artifact.id(), ArtifactAccessContext.authenticated(fixture.principal())).isEmpty());

        auditLogger.failArtifactAudit().set(false);
        assertArrayEquals(new byte[]{1, 2, 3}, store.read(
                artifact.id(), ArtifactAccessContext.authenticated(fixture.principal()))
                .orElseThrow().bytes());
    }

    @Test
    void recordsTrustedOwnershipForCreateReadAndDeniedEvents() throws Exception {
        Fixture owner = fixture("artifact-audit-context-owner");
        Fixture attacker = fixture("artifact-audit-context-attacker");
        ChartArtifactStore.ChartArtifact artifact = store.save(
                owner.context("artifact-create-request"), new byte[]{1, 2, 3}, 10, 10);
        ArtifactAccessContext ownerRead = ArtifactAccessContext.authenticated(owner.principal());

        assertTrue(store.read(artifact.id(), ownerRead).isPresent());
        assertTrue(store.read(
                artifact.id(), ArtifactAccessContext.authenticated(attacker.principal())).isEmpty());

        ArtifactSecurityAuditEvent create = auditLogger.events().stream()
                .filter(event -> event.operation()
                        == com.example.harness.security.ArtifactSecurityOperation.CREATE)
                .findFirst().orElseThrow();
        assertEquals(artifact.id(), create.artifactId());
        assertEquals(owner.principal().id(), create.principalId());
        assertEquals(owner.task().taskId(), create.taskId());
        assertEquals("artifact-create-request", create.requestId());
        assertEquals(SecurityAuditOutcome.ALLOWED, create.outcome());

        ArtifactSecurityAuditEvent read = auditLogger.events().stream()
                .filter(event -> event.operation()
                        == com.example.harness.security.ArtifactSecurityOperation.READ)
                .filter(event -> event.outcome() == SecurityAuditOutcome.ALLOWED)
                .findFirst().orElseThrow();
        assertEquals(ownerRead.requestId(), read.requestId());
        assertEquals(owner.task().taskId(), read.taskId());
    }

    @Test
    void concurrentRequestsNeverMixPrincipalOwnership() throws Exception {
        Fixture userA = fixture("artifact-concurrent-a");
        Fixture userB = fixture("artifact-concurrent-b");
        ChartArtifactStore.ChartArtifact artifactA = store.save(
                userA.context("concurrent-a"), new byte[]{1}, 10, 10);
        ChartArtifactStore.ChartArtifact artifactB = store.save(
                userB.context("concurrent-b"), new byte[]{2}, 10, 10);
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Boolean>> calls = new ArrayList<>();
            for (int index = 0; index < 40; index++) {
                calls.add(() -> store.read(
                        artifactA.id(), ArtifactAccessContext.authenticated(userA.principal()))
                        .isPresent());
                calls.add(() -> store.read(
                        artifactA.id(), ArtifactAccessContext.authenticated(userB.principal()))
                        .isEmpty());
                calls.add(() -> store.read(
                        artifactB.id(), ArtifactAccessContext.authenticated(userB.principal()))
                        .isPresent());
                calls.add(() -> store.read(
                        artifactB.id(), ArtifactAccessContext.authenticated(userA.principal()))
                        .isEmpty());
            }
            List<Future<Boolean>> results = executor.invokeAll(calls);
            for (Future<Boolean> result : results) {
                assertTrue(result.get());
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private Fixture fixture(String principalId) {
        Principal principal = principal(principalId);
        return new Fixture(principal, taskStore.create(principal, "artifact test"));
    }

    private record Fixture(Principal principal, TaskState task) {
        private SecurityContext context(String requestId) {
            return new SecurityContext(
                    principal, "generate_chart", "default", task.taskId(), requestId);
        }
    }

    private static final class RecordingAuditLogger implements SecurityAuditLogger {
        private final List<ArtifactSecurityAuditEvent> events = new CopyOnWriteArrayList<>();
        private final AtomicBoolean failArtifactAudit = new AtomicBoolean();

        @Override
        public void record(SecurityAuditEvent event) {
        }

        @Override
        public void recordArtifact(ArtifactSecurityAuditEvent event) {
            if (failArtifactAudit.get()) {
                throw new IllegalStateException("audit unavailable");
            }
            events.add(event);
        }

        private List<ArtifactSecurityAuditEvent> events() {
            return List.copyOf(events);
        }

        private AtomicBoolean failArtifactAudit() {
            return failArtifactAudit;
        }
    }
}
