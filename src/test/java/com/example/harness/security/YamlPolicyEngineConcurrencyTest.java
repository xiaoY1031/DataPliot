package com.example.harness.security;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class YamlPolicyEngineConcurrencyTest {

    private static final String POLICY_LOCATION = "thread-bound:policy";

    @Test
    void concurrentFirstRegistrationOfSameVersionAndDifferentContentHasOneWinner()
            throws Exception {
        ThreadBoundPolicyLoader loader = new ThreadBoundPolicyLoader();
        List<PolicyLoadAuditEvent> loadFailures = new CopyOnWriteArrayList<>();
        YamlPolicyEngine engine = new YamlPolicyEngine(
                loader, POLICY_LOCATION, auditLogger(loadFailures));
        String contentA = policy("v1", "ALLOW");
        String contentB = policy("v1", "DENY");

        List<Attempt> attempts = runConcurrently(engine, loader, contentA, contentB);

        List<Attempt> successes = attempts.stream().filter(Attempt::succeeded).toList();
        List<Attempt> failures = attempts.stream().filter(attempt -> !attempt.succeeded()).toList();
        assertEquals(1, successes.size());
        assertEquals(1, failures.size());
        assertEquals(SecurityErrorCode.POLICY_VERSION_CONFLICT, failures.get(0).error());

        PolicySnapshot winner = successes.get(0).snapshot();
        assertEquals(1, loadFailures.size());
        assertEquals(SecurityErrorCode.POLICY_VERSION_CONFLICT.code(),
                loadFailures.get(0).errorCode());
        assertEquals(winner.version().value(), loadFailures.get(0).retainedPolicyVersion());
        assertEquals(winner.snapshotId().value(), loadFailures.get(0).retainedSnapshotId());

        PolicySnapshot retained = retainedSnapshot(engine, loader);
        assertEquals(winner.version(), retained.version());
        assertEquals(winner.snapshotId(), retained.snapshotId());
        assertEquals(winner.dataSourceAccess("default"), retained.dataSourceAccess("default"));
    }

    @Test
    void concurrentFirstRegistrationOfSameVersionAndSameContentIsIdempotent()
            throws Exception {
        ThreadBoundPolicyLoader loader = new ThreadBoundPolicyLoader();
        List<PolicyLoadAuditEvent> loadFailures = new CopyOnWriteArrayList<>();
        YamlPolicyEngine engine = new YamlPolicyEngine(
                loader, POLICY_LOCATION, auditLogger(loadFailures));
        String content = policy("v1", "ALLOW");

        List<Attempt> attempts = runConcurrently(engine, loader, content, content);

        assertTrue(attempts.stream().allMatch(Attempt::succeeded));
        assertEquals(attempts.get(0).snapshot().snapshotId(),
                attempts.get(1).snapshot().snapshotId());
        assertEquals(attempts.get(0).snapshot().version(),
                attempts.get(1).snapshot().version());
        assertTrue(loadFailures.isEmpty());

        PolicySnapshot retained = retainedSnapshot(engine, loader);
        assertEquals(attempts.get(0).snapshot().snapshotId(), retained.snapshotId());
    }

    @Test
    void concurrentDifferentVersionUpdatesPublishOneCompleteSnapshotAndRegisterBoth()
            throws Exception {
        ThreadBoundPolicyLoader loader = new ThreadBoundPolicyLoader();
        YamlPolicyEngine engine = new YamlPolicyEngine(loader, POLICY_LOCATION);
        String contentA = policy("v1", "ALLOW");
        String contentB = policy("v2", "DENY");
        PolicySnapshot expectedA = loadSeparately(contentA);
        PolicySnapshot expectedB = loadSeparately(contentB);

        List<Attempt> attempts = runConcurrently(engine, loader, contentA, contentB);

        assertTrue(attempts.stream().allMatch(Attempt::succeeded));
        assertTrue(attempts.stream().map(Attempt::snapshot)
                .anyMatch(snapshot -> snapshot.snapshotId().equals(expectedA.snapshotId())));
        assertTrue(attempts.stream().map(Attempt::snapshot)
                .anyMatch(snapshot -> snapshot.snapshotId().equals(expectedB.snapshotId())));

        PolicySnapshot retained = retainedSnapshot(engine, loader);
        assertTrue(retained.snapshotId().equals(expectedA.snapshotId())
                || retained.snapshotId().equals(expectedB.snapshotId()));
        assertCompleteKnownSnapshot(retained, expectedA, expectedB);

        assertSuccessfulReload(engine, loader, contentA, expectedA);
        assertSuccessfulReload(engine, loader, contentB, expectedB);

        Attempt conflict = attempt(engine, loader, policy("v1", "DENY"));
        assertFalse(conflict.succeeded());
        assertEquals(SecurityErrorCode.POLICY_VERSION_CONFLICT, conflict.error());
        PolicySnapshot afterConflict = retainedSnapshot(engine, loader);
        assertEquals(expectedB.version(), afterConflict.version());
        assertEquals(expectedB.snapshotId(), afterConflict.snapshotId());
    }

    @Test
    void concurrentValidUpdateAndInvalidReloadExposeOnlyCompleteOldOrNewSnapshot()
            throws Exception {
        ThreadBoundPolicyLoader loader = new ThreadBoundPolicyLoader();
        YamlPolicyEngine engine = new YamlPolicyEngine(loader, POLICY_LOCATION);
        PolicySnapshot oldSnapshot = successfulLoad(
                engine, loader, policy("v1", "ALLOW"));
        String updatedPolicy = policy("v2", "DENY");
        PolicySnapshot expectedUpdated = loadSeparately(updatedPolicy);

        List<Attempt> attempts = runConcurrently(
                engine, loader, updatedPolicy, "not-a-policy-document");

        assertTrue(attempts.stream().allMatch(Attempt::succeeded));
        PolicySnapshot updateResult = attempts.get(0).snapshot();
        PolicySnapshot reloadResult = attempts.get(1).snapshot();
        assertEquals(expectedUpdated.version(), updateResult.version());
        assertEquals(expectedUpdated.snapshotId(), updateResult.snapshotId());
        assertCompleteKnownSnapshot(reloadResult, oldSnapshot, expectedUpdated);

        PolicySnapshot retained = retainedSnapshot(engine, loader);
        assertEquals(expectedUpdated.version(), retained.version());
        assertEquals(expectedUpdated.snapshotId(), retained.snapshotId());
        assertEquals(PolicyAccess.DENY, retained.dataSourceAccess("default"));
    }

    private List<Attempt> runConcurrently(
            YamlPolicyEngine engine,
            ThreadBoundPolicyLoader loader,
            String firstPolicy,
            String secondPolicy) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Attempt> first = executor.submit(
                    () -> synchronizedAttempt(engine, loader, firstPolicy, ready, start));
            Future<Attempt> second = executor.submit(
                    () -> synchronizedAttempt(engine, loader, secondPolicy, ready, start));
            assertTrue(ready.await(5, TimeUnit.SECONDS), "并发测试线程没有及时就绪");
            start.countDown();
            return List.of(
                    first.get(5, TimeUnit.SECONDS),
                    second.get(5, TimeUnit.SECONDS));
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS),
                    "并发测试线程没有及时结束");
        }
    }

    private Attempt synchronizedAttempt(
            YamlPolicyEngine engine,
            ThreadBoundPolicyLoader loader,
            String policy,
            CountDownLatch ready,
            CountDownLatch start) throws InterruptedException {
        loader.bind(policy);
        ready.countDown();
        try {
            start.await();
            return attemptBound(engine);
        } finally {
            loader.clear();
        }
    }

    private Attempt attempt(
            YamlPolicyEngine engine,
            ThreadBoundPolicyLoader loader,
            String policy) {
        loader.bind(policy);
        try {
            return attemptBound(engine);
        } finally {
            loader.clear();
        }
    }

    private Attempt attemptBound(YamlPolicyEngine engine) {
        try {
            return Attempt.success(engine.acquireSnapshot());
        } catch (SecurityAccessException error) {
            return Attempt.failure(error.error());
        }
    }

    private PolicySnapshot successfulLoad(
            YamlPolicyEngine engine,
            ThreadBoundPolicyLoader loader,
            String policy) {
        Attempt result = attempt(engine, loader, policy);
        assertTrue(result.succeeded());
        return result.snapshot();
    }

    private PolicySnapshot retainedSnapshot(
            YamlPolicyEngine engine,
            ThreadBoundPolicyLoader loader) {
        return successfulLoad(engine, loader, "not-a-policy-document");
    }

    private PolicySnapshot loadSeparately(String policy) {
        ThreadBoundPolicyLoader loader = new ThreadBoundPolicyLoader();
        return successfulLoad(
                new YamlPolicyEngine(loader, POLICY_LOCATION), loader, policy);
    }

    private void assertSuccessfulReload(
            YamlPolicyEngine engine,
            ThreadBoundPolicyLoader loader,
            String policy,
            PolicySnapshot expected) {
        PolicySnapshot actual = successfulLoad(engine, loader, policy);
        assertEquals(expected.version(), actual.version());
        assertEquals(expected.snapshotId(), actual.snapshotId());
        assertEquals(expected.dataSourceAccess("default"),
                actual.dataSourceAccess("default"));
    }

    private void assertCompleteKnownSnapshot(
            PolicySnapshot actual,
            PolicySnapshot first,
            PolicySnapshot second) {
        if (actual.version().equals(first.version())) {
            assertEquals(first.snapshotId(), actual.snapshotId());
            assertEquals(first.dataSourceAccess("default"),
                    actual.dataSourceAccess("default"));
            assertNotEquals(second.snapshotId(), actual.snapshotId());
            return;
        }
        assertEquals(second.version(), actual.version());
        assertEquals(second.snapshotId(), actual.snapshotId());
        assertEquals(second.dataSourceAccess("default"),
                actual.dataSourceAccess("default"));
        assertNotEquals(first.snapshotId(), actual.snapshotId());
    }

    private SecurityAuditLogger auditLogger(List<PolicyLoadAuditEvent> loadFailures) {
        return new SecurityAuditLogger() {
            @Override
            public void record(SecurityAuditEvent event) {
            }

            @Override
            public void recordPolicyLoadFailure(PolicyLoadAuditEvent event) {
                loadFailures.add(event);
            }
        };
    }

    private String policy(String version, String access) {
        return """
                version: "%s"
                principals: [allowed]
                tools: [execute_readonly_sql]
                datasources:
                  default:
                    access: %s
                authorizations:
                  - principal: allowed
                    tool: execute_readonly_sql
                    datasource: default
                    operations: [TOOL_EXECUTE, SQL_QUERY]
                """.formatted(version, access);
    }

    private record Attempt(PolicySnapshot snapshot, SecurityErrorCode error) {

        static Attempt success(PolicySnapshot snapshot) {
            return new Attempt(snapshot, null);
        }

        static Attempt failure(SecurityErrorCode error) {
            return new Attempt(null, error);
        }

        boolean succeeded() {
            return snapshot != null;
        }
    }

    private static final class ThreadBoundPolicyLoader extends DefaultResourceLoader {

        private final ThreadLocal<byte[]> policyByThread = new ThreadLocal<>();

        void bind(String policy) {
            policyByThread.set(policy.getBytes(StandardCharsets.UTF_8));
        }

        void clear() {
            policyByThread.remove();
        }

        @Override
        public Resource getResource(String location) {
            byte[] policy = policyByThread.get();
            if (policy == null) {
                throw new IllegalStateException("当前线程未绑定测试策略");
            }
            return new ByteArrayResource(policy, Thread.currentThread().getName());
        }
    }
}
