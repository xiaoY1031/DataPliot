package com.example.harness.tool;

import com.example.harness.security.ArtifactAccessContext;
import com.example.harness.security.ArtifactSecurityAuditEvent;
import com.example.harness.security.ArtifactSecurityOperation;
import com.example.harness.security.Principal;
import com.example.harness.security.SecurityAuditLogger;
import com.example.harness.security.SecurityAuditOutcome;
import com.example.harness.security.SecurityContext;
import com.example.harness.task.TaskStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** 保存并授权读取已验证 PNG；Artifact 身份和文件路径均由服务端生成。 */
@Component
@ConditionalOnProperty(prefix = "datapilot.chart", name = "enabled", havingValue = "true")
public class ChartArtifactStore {

    static final String CONTEXT_REQUIRED = "ARTIFACT_CONTEXT_REQUIRED";
    static final String TASK_ACCESS_DENIED = "ARTIFACT_TASK_ACCESS_DENIED";
    static final String ACCESS_DENIED = "ARTIFACT_ACCESS_DENIED";
    static final String NOT_FOUND = "ARTIFACT_NOT_FOUND";
    static final String EXPIRED = "ARTIFACT_EXPIRED";
    static final String PATH_INVALID = "ARTIFACT_PATH_INVALID";
    static final String FILE_MISSING = "ARTIFACT_FILE_MISSING";
    static final String CONTENT_MISMATCH = "ARTIFACT_CONTENT_MISMATCH";
    static final String AUDIT_UNAVAILABLE = "ARTIFACT_AUDIT_UNAVAILABLE";

    private final ChartGenerationProperties properties;
    private final TaskStore taskStore;
    private final SecurityAuditLogger auditLogger;
    private final Path root;
    private final ConcurrentMap<String, StoredArtifact> artifacts = new ConcurrentHashMap<>();

    public ChartArtifactStore(
            ChartGenerationProperties properties,
            TaskStore taskStore,
            SecurityAuditLogger auditLogger) {
        this.properties = properties;
        this.taskStore = taskStore;
        this.auditLogger = auditLogger;
        this.root = initializeRoot(properties.getOutputDirectory());
        cleanup();
    }

    public synchronized ChartArtifact save(
            SecurityContext context,
            byte[] png,
            int width,
            int height) throws ArtifactStoreException {
        validateCreationContext(context);
        try {
            taskStore.require(context.taskId(), context.principal());
        } catch (RuntimeException e) {
            recordDenied(null, context.principal(), context.taskId(), context.requestId(),
                    ArtifactSecurityOperation.CREATE, TASK_ACCESS_DENIED);
            throw new ArtifactStoreException(TASK_ACCESS_DENIED, "Artifact 创建上下文不可用。");
        }
        validateConfiguration();
        if (png == null || png.length == 0 || png.length > properties.getMaxImageBytes()) {
            recordExecutionFailure(null, context.principal(), context.taskId(), context.requestId(),
                    ArtifactSecurityOperation.CREATE, "CHART_OUTPUT_TOO_LARGE");
            throw new ArtifactStoreException("CHART_OUTPUT_TOO_LARGE", "图表文件为空或超过大小限制。");
        }
        if (!validRoot()) {
            recordExecutionFailure(null, context.principal(), context.taskId(), context.requestId(),
                    ArtifactSecurityOperation.CREATE, PATH_INVALID);
            throw new ArtifactStoreException(PATH_INVALID, "Artifact 存储不可用。");
        }

        cleanup();
        String id = UUID.randomUUID().toString();
        Path target = artifactPath(id);
        Path temporary = temporaryPath(id);
        try {
            Files.write(temporary, png, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailure) {
                Files.move(temporary, target);
            }
            Instant now = Instant.now();
            ChartArtifact artifact = new ChartArtifact(
                    id,
                    context.principal().id(),
                    context.taskId(),
                    context.requestId(),
                    width,
                    height,
                    png.length,
                    now,
                    now.plus(Duration.ofHours(properties.getRetentionHours())));
            StoredArtifact stored = new StoredArtifact(artifact, target, sha256(png));
            if (!recordAllowed(stored, context.principal(), context.requestId(),
                    ArtifactSecurityOperation.CREATE)) {
                deleteQuietly(target);
                throw new ArtifactStoreException(AUDIT_UNAVAILABLE, "Artifact 安全审计不可用。");
            }
            artifacts.put(id, stored);
            enforceMaxArtifacts();
            return artifact;
        } catch (ArtifactStoreException e) {
            deleteQuietly(temporary);
            deleteQuietly(target);
            throw e;
        } catch (IOException | RuntimeException e) {
            deleteQuietly(temporary);
            deleteQuietly(target);
            recordExecutionFailure(id, context.principal(), context.taskId(), context.requestId(),
                    ArtifactSecurityOperation.CREATE, "CHART_ARTIFACT_WRITE_FAILED");
            throw new ArtifactStoreException(
                    "CHART_ARTIFACT_WRITE_FAILED", "图表 Artifact 保存失败。");
        }
    }

    /** 唯一的 Artifact 内容读取入口；授权与审计成功之前不会打开文件内容。 */
    public synchronized Optional<ChartArtifactContent> read(
            String id,
            ArtifactAccessContext accessContext) {
        Principal principal = accessContext == null ? null : accessContext.principal();
        String requestId = accessContext == null ? null : accessContext.requestId();
        if (principal == null) {
            recordDenied(id, null, null, requestId,
                    ArtifactSecurityOperation.READ, CONTEXT_REQUIRED);
            return Optional.empty();
        }
        if (!validArtifactId(id)) {
            recordDenied(id, principal, null, requestId,
                    ArtifactSecurityOperation.READ, NOT_FOUND);
            return Optional.empty();
        }

        StoredArtifact stored = artifacts.get(id);
        if (stored == null) {
            recordDenied(id, principal, null, requestId,
                    ArtifactSecurityOperation.READ, NOT_FOUND);
            return Optional.empty();
        }
        ChartArtifact artifact = stored.artifact();
        if (!artifact.principalId().equals(principal.id())) {
            recordDenied(id, principal, artifact.taskId(), requestId,
                    ArtifactSecurityOperation.READ, ACCESS_DENIED);
            return Optional.empty();
        }
        try {
            taskStore.require(artifact.taskId(), principal);
        } catch (RuntimeException e) {
            recordDenied(id, principal, artifact.taskId(), requestId,
                    ArtifactSecurityOperation.READ, TASK_ACCESS_DENIED);
            return Optional.empty();
        }
        if (artifact.expiresAt().isBefore(Instant.now())) {
            remove(id, stored);
            recordDenied(id, principal, artifact.taskId(), requestId,
                    ArtifactSecurityOperation.READ, EXPIRED);
            return Optional.empty();
        }

        String fileValidationError = validateStoredFile(id, stored);
        if (fileValidationError != null) {
            remove(id, stored);
            recordDenied(id, principal, artifact.taskId(), requestId,
                    ArtifactSecurityOperation.READ, fileValidationError);
            return Optional.empty();
        }
        if (!recordAllowed(stored, principal, requestId, ArtifactSecurityOperation.READ)) {
            return Optional.empty();
        }

        try {
            byte[] bytes = readBytesWithoutFollowingLinks(stored.path());
            if (bytes.length != artifact.sizeBytes()
                    || bytes.length > properties.getMaxImageBytes()
                    || !MessageDigest.isEqual(stored.sha256(), sha256(bytes))) {
                remove(id, stored);
                recordExecutionFailure(id, principal, artifact.taskId(), requestId,
                        ArtifactSecurityOperation.READ, CONTENT_MISMATCH);
                return Optional.empty();
            }
            return Optional.of(new ChartArtifactContent(artifact, bytes));
        } catch (IOException | RuntimeException e) {
            remove(id, stored);
            recordExecutionFailure(id, principal, artifact.taskId(), requestId,
                    ArtifactSecurityOperation.READ, FILE_MISSING);
            return Optional.empty();
        }
    }

    synchronized void cleanup() {
        if (!validRoot()) {
            return;
        }
        Instant now = Instant.now();
        artifacts.forEach((id, stored) -> {
            if (stored.artifact().expiresAt().isBefore(now)
                    || !Files.isRegularFile(stored.path(), LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(stored.path())) {
                remove(id, stored);
            }
        });
        try (var files = Files.list(root)) {
            files.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(this::managedArtifactFile)
                    .forEach(path -> {
                        boolean referenced = artifacts.values().stream()
                                .anyMatch(stored -> stored.path().equals(path));
                        try {
                            Instant modified = Files.getLastModifiedTime(
                                    path, LinkOption.NOFOLLOW_LINKS).toInstant();
                            if (!referenced
                                    && modified.plus(Duration.ofHours(properties.getRetentionHours()))
                                    .isBefore(now)) {
                                Files.deleteIfExists(path);
                            }
                        } catch (IOException ignored) {
                        }
                    });
        } catch (IOException ignored) {
        }
        enforceMaxArtifacts();
    }

    private void validateCreationContext(SecurityContext context) throws ArtifactStoreException {
        if (context == null || context.principal() == null
                || context.taskId() == null || context.taskId().isBlank()
                || context.requestId() == null || context.requestId().isBlank()) {
            recordDenied(null, context == null ? null : context.principal(),
                    context == null ? null : context.taskId(),
                    context == null ? null : context.requestId(),
                    ArtifactSecurityOperation.CREATE, CONTEXT_REQUIRED);
            throw new ArtifactStoreException(CONTEXT_REQUIRED, "Artifact 创建上下文不可用。");
        }
    }

    private String validateStoredFile(String id, StoredArtifact stored) {
        if (!validRoot()) {
            return PATH_INVALID;
        }
        Path expected = artifactPath(id);
        if (!stored.path().equals(expected)
                || !expected.getParent().equals(root)
                || Files.isSymbolicLink(expected)) {
            return PATH_INVALID;
        }
        try {
            Path real = expected.toRealPath(LinkOption.NOFOLLOW_LINKS);
            if (!real.equals(expected) || !real.startsWith(root)) {
                return PATH_INVALID;
            }
            BasicFileAttributes attributes = Files.readAttributes(
                    expected, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile()) {
                return PATH_INVALID;
            }
            if (attributes.size() <= 0
                    || attributes.size() != stored.artifact().sizeBytes()
                    || attributes.size() > properties.getMaxImageBytes()) {
                return CONTENT_MISMATCH;
            }
            return null;
        } catch (IOException e) {
            return FILE_MISSING;
        }
    }

    private byte[] readBytesWithoutFollowingLinks(Path path) throws IOException {
        try (SeekableByteChannel channel = Files.newByteChannel(
                path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long declaredSize = channel.size();
            if (declaredSize <= 0 || declaredSize > properties.getMaxImageBytes()) {
                throw new IOException("Artifact size is invalid");
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream((int) declaredSize);
            ByteBuffer buffer = ByteBuffer.allocate(8192);
            int total = 0;
            int read;
            while ((read = channel.read(buffer)) >= 0) {
                if (read == 0) {
                    continue;
                }
                buffer.flip();
                int count = buffer.remaining();
                total += count;
                if (total > properties.getMaxImageBytes()) {
                    throw new IOException("Artifact exceeds size limit");
                }
                output.write(buffer.array(), buffer.position(), count);
                buffer.clear();
            }
            return output.toByteArray();
        }
    }

    private void enforceMaxArtifacts() {
        if (properties.getMaxArtifacts() <= 0) {
            return;
        }
        artifacts.values().stream()
                .sorted(Comparator.comparing(stored -> stored.artifact().createdAt()))
                .limit(Math.max(0, artifacts.size() - properties.getMaxArtifacts()))
                .toList()
                .forEach(stored -> remove(stored.artifact().id(), stored));
    }

    private void validateConfiguration() throws ArtifactStoreException {
        if (properties.getRetentionHours() <= 0 || properties.getMaxArtifacts() <= 0) {
            throw new ArtifactStoreException(
                    "CHART_CONFIGURATION_INVALID", "图表保留时间和最大 Artifact 数量必须大于 0。");
        }
    }

    private boolean recordAllowed(
            StoredArtifact stored,
            Principal principal,
            String requestId,
            ArtifactSecurityOperation operation) {
        return recordAudit(new ArtifactSecurityAuditEvent(
                stored.artifact().id(), principal == null ? null : principal.id(),
                stored.artifact().taskId(), requestId, operation, true, Instant.now(), null,
                SecurityAuditOutcome.ALLOWED));
    }

    private void recordDenied(
            String artifactId,
            Principal principal,
            String taskId,
            String requestId,
            ArtifactSecurityOperation operation,
            String errorCode) {
        recordAudit(new ArtifactSecurityAuditEvent(
                artifactId, principal == null ? null : principal.id(), taskId, requestId,
                operation, false, Instant.now(), errorCode, SecurityAuditOutcome.DENIED));
    }

    private void recordExecutionFailure(
            String artifactId,
            Principal principal,
            String taskId,
            String requestId,
            ArtifactSecurityOperation operation,
            String errorCode) {
        recordAudit(new ArtifactSecurityAuditEvent(
                artifactId, principal == null ? null : principal.id(), taskId, requestId,
                operation, true, Instant.now(), errorCode,
                SecurityAuditOutcome.EXECUTION_FAILED));
    }

    private boolean recordAudit(ArtifactSecurityAuditEvent event) {
        try {
            auditLogger.recordArtifact(event);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void remove(String id, StoredArtifact stored) {
        if (stored != null) {
            artifacts.remove(id, stored);
            deleteQuietly(stored.path());
        }
    }

    private void deleteQuietly(Path path) {
        if (path == null
                || !validRoot()
                || !path.normalize().getParent().equals(root)) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
        }
    }

    private Path initializeRoot(String configured) {
        Path configuredRoot = configured == null || configured.isBlank()
                ? Path.of(System.getProperty("java.io.tmpdir"), "datapilot", "chart-artifacts")
                : Path.of(configured);
        configuredRoot = configuredRoot.toAbsolutePath().normalize();
        try {
            Files.createDirectories(configuredRoot);
            if (Files.isSymbolicLink(configuredRoot)) {
                throw new IllegalStateException("Artifact 根目录不能是符号链接");
            }
            return configuredRoot.toRealPath();
        } catch (IOException e) {
            throw new IllegalStateException("无法初始化 Artifact 存储目录", e);
        }
    }

    private boolean validRoot() {
        try {
            return Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isSymbolicLink(root)
                    && root.toRealPath().equals(root);
        } catch (IOException e) {
            return false;
        }
    }

    private Path artifactPath(String id) {
        return root.resolve(id + ".png").normalize();
    }

    private Path temporaryPath(String id) {
        return root.resolve(id + ".tmp").normalize();
    }

    private boolean validArtifactId(String id) {
        if (id == null) {
            return false;
        }
        try {
            return UUID.fromString(id).toString().equalsIgnoreCase(id);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private boolean managedArtifactFile(Path path) {
        String name = path.getFileName().toString();
        if (!(name.endsWith(".png") || name.endsWith(".tmp"))) {
            return false;
        }
        return validArtifactId(name.substring(0, name.length() - 4));
    }

    private byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    public record ChartArtifact(
            String id,
            String principalId,
            String taskId,
            String requestId,
            int width,
            int height,
            long sizeBytes,
            Instant createdAt, Instant expiresAt) {

        public ChartArtifact {
            if (id == null || id.isBlank()
                    || principalId == null || principalId.isBlank()
                    || taskId == null || taskId.isBlank()
                    || requestId == null || requestId.isBlank()) {
                throw new IllegalArgumentException("Artifact 所有权元数据不能为空");
            }
        }
    }

    public record ChartArtifactContent(ChartArtifact artifact, byte[] bytes) {
        public ChartArtifactContent {
            bytes = bytes.clone();
        }

        @Override
        public byte[] bytes() {
            return bytes.clone();
        }
    }

    private record StoredArtifact(ChartArtifact artifact, Path path, byte[] sha256) {
        private StoredArtifact {
            sha256 = Arrays.copyOf(sha256, sha256.length);
        }

        @Override
        public byte[] sha256() {
            return Arrays.copyOf(sha256, sha256.length);
        }
    }

    public static class ArtifactStoreException extends Exception {
        private final String errorCode;
        public ArtifactStoreException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public String errorCode() {
            return errorCode;
        }
    }
}
