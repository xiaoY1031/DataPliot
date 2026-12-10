package com.example.harness.agent;

import com.example.harness.task.TaskState;
import com.example.harness.task.TaskStore;
import com.example.harness.task.SkillStrategy;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static com.example.harness.security.SecurityTestSupport.principal;

class AgentRuntimeTest {

    @Test
    void createsTaskAndCompletesIt() {
        TaskStore store = new TaskStore();
        AgentLoop loop = mock(AgentLoop.class);
        var principal = principal();
        when(loop.run(org.mockito.ArgumentMatchers.eq(principal),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq("第一轮"))).thenReturn("回答一");
        AgentRuntime runtime = new AgentRuntime(loop, store);

        AgentRuntime.AgentResult result = runtime.run(principal, null, "第一轮");
        TaskState task = store.require(result.taskId(), principal);

        assertEquals("回答一", result.answer());
        assertEquals("第一轮", task.goal());
        assertEquals(SkillStrategy.PRELOADED, task.skillStrategy());
        assertEquals(TaskState.Status.COMPLETED, task.status());
        verify(loop).run(principal, task, "第一轮");
    }

    @Test
    void allowsStructuredCallerToCreateNoSkillTaskExplicitly() {
        TaskStore store = new TaskStore();
        AgentLoop loop = mock(AgentLoop.class);
        var principal = principal();
        when(loop.run(eq(principal), org.mockito.ArgumentMatchers.any(), eq("固定店铺计数")))
                .thenReturn("42");
        AgentRuntime runtime = new AgentRuntime(loop, store);

        AgentRuntime.AgentResult result = runtime.run(
                principal, null, "固定店铺计数", SkillStrategy.NO_SKILL);

        TaskState task = store.require(result.taskId(), principal);
        assertEquals(SkillStrategy.NO_SKILL, task.skillStrategy());
        assertEquals("42", result.answer());
    }

    @Test
    void continuesExistingTaskAndMarksFailure() {
        TaskStore store = new TaskStore();
        var principal = principal();
        TaskState task = store.create(principal, "初始目标");
        AgentLoop loop = mock(AgentLoop.class);
        when(loop.run(principal, task, "继续")).thenThrow(new IllegalStateException("模型失败"));
        AgentRuntime runtime = new AgentRuntime(loop, store);

        var error = assertThrows(IllegalStateException.class,
                () -> runtime.run(principal, task.taskId(), "继续"));

        assertEquals("模型失败", error.getMessage());
        assertEquals(TaskState.Status.FAILED, task.status());
        assertEquals("模型失败", task.lastError());
    }

    @Test
    void rejectsUnknownTaskId() {
        AgentRuntime runtime = new AgentRuntime(mock(AgentLoop.class), new TaskStore());
        assertThrows(TaskStore.UnknownTaskException.class,
                () -> runtime.run(principal(), "missing", "继续"));
    }

    @Test
    void rejectsAnotherPrincipalBeforeEnteringAgentLoop() {
        TaskStore store = new TaskStore();
        var owner = principal("owner-a");
        var other = principal("owner-b");
        TaskState task = store.create(owner, "私有任务");
        AgentLoop loop = mock(AgentLoop.class);
        AgentRuntime runtime = new AgentRuntime(loop, store);

        assertThrows(TaskStore.TaskAccessDeniedException.class,
                () -> runtime.run(other, task.taskId(), "越权继续"));

        verifyNoInteractions(loop);
        assertEquals(TaskState.Status.CREATED, task.status());
    }

    @Test
    void serializesConcurrentRequestsForTheSameTask() throws Exception {
        ObservingTaskStore store = new ObservingTaskStore();
        var owner = principal("owner-a");
        TaskState task = store.create(owner, "串行任务");
        AgentLoop loop = mock(AgentLoop.class);
        CountDownLatch firstEnteredLoop = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondEnteredLoop = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        when(loop.run(eq(owner), eq(task), anyString())).thenAnswer(invocation -> {
            String message = invocation.getArgument(2);
            int current = active.incrementAndGet();
            maxActive.accumulateAndGet(current, Math::max);
            try {
                if ("first".equals(message)) {
                    firstEnteredLoop.countDown();
                    await(releaseFirst);
                } else {
                    secondEnteredLoop.countDown();
                }
                return "answer-" + message;
            } finally {
                active.decrementAndGet();
            }
        });
        AgentRuntime runtime = new AgentRuntime(loop, store);
        ExecutorService workers = Executors.newFixedThreadPool(2);

        try {
            var first = workers.submit(() -> runtime.run(owner, task.taskId(), "first"));
            assertTrue(firstEnteredLoop.await(2, TimeUnit.SECONDS));
            var second = workers.submit(() -> runtime.run(owner, task.taskId(), "second"));
            assertTrue(store.secondLockAttempt.await(2, TimeUnit.SECONDS));
            assertFalse(secondEnteredLoop.await(200, TimeUnit.MILLISECONDS));

            releaseFirst.countDown();
            assertEquals("answer-first", first.get(2, TimeUnit.SECONDS).answer());
            assertEquals("answer-second", second.get(2, TimeUnit.SECONDS).answer());
        } finally {
            releaseFirst.countDown();
            workers.shutdownNow();
        }

        assertEquals(1, maxActive.get());
        assertEquals(TaskState.Status.COMPLETED, task.status());
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(2, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待并发测试同步点超时");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static final class ObservingTaskStore extends TaskStore {
        private final AtomicInteger lockAttempts = new AtomicInteger();
        private final CountDownLatch secondLockAttempt = new CountDownLatch(1);

        @Override
        public <T> T withTaskLock(
                String taskId,
                com.example.harness.security.Principal principal,
                TaskOperation<T> operation) {
            if (lockAttempts.incrementAndGet() == 2) {
                secondLockAttempt.countDown();
            }
            return super.withTaskLock(taskId, principal, operation);
        }
    }
}
