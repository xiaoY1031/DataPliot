package com.example.harness.agent;

import com.example.harness.security.Principal;
import com.example.harness.task.SkillStrategy;
import com.example.harness.task.TaskState;
import com.example.harness.task.TaskStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/** 对外提供稳定的 Agent 执行入口，当前委托统一的 AgentLoop。 */
@Component
public class AgentRuntime {

    private static final Logger log = LoggerFactory.getLogger(AgentRuntime.class);

    private final AgentLoop agentLoop;
    private final TaskStore taskStore;

    public AgentRuntime(AgentLoop agentLoop, TaskStore taskStore) {
        this.agentLoop = agentLoop;
        this.taskStore = taskStore;
    }

    /** 不传 taskId 时创建新任务；传入时继续已有任务。 */
    public AgentResult run(
            Principal principal,
            String requestedTaskId,
            String userMessage) {
        return run(principal, requestedTaskId, userMessage, SkillStrategy.PRELOADED);
    }

    /**
     * 仅在创建新 Task 时应用 requestedNewTaskStrategy；继续已有 Task 时始终使用其既有策略。
     * 生产聊天入口默认调用三参数重载，因此自由文本任务固定使用 PRELOADED。
     */
    public AgentResult run(
            Principal principal,
            String requestedTaskId,
            String userMessage,
            SkillStrategy requestedNewTaskStrategy) {
        long startedAt = System.nanoTime();
        String taskId = "unresolved";
        try {
            TaskState task = requestedTaskId == null || requestedTaskId.isBlank()
                    ? taskStore.create(principal, userMessage, requestedNewTaskStrategy)
                    : taskStore.require(requestedTaskId, principal);
            taskId = task.taskId();
            MDC.put("taskId", taskId);
            log.info("Turn 开始 taskId={} goalLength={} skillStrategy={}",
                    taskId, task.goal().length(), task.skillStrategy());

            AgentResult result = taskStore.withTaskLock(taskId, principal, lockedTask -> {
                int initialModelRequests = lockedTask.modelRequestCount();
                int initialToolCalls = lockedTask.toolCallCount();
                int initialToolFailures = lockedTask.toolFailureCount();
                long initialPromptTokens = lockedTask.promptTokenCount();
                long initialCompletionTokens = lockedTask.completionTokenCount();
                long initialTotalTokens = lockedTask.totalTokenCount();
                int initialUsageReports = lockedTask.modelUsageReportCount();
                taskStore.start(lockedTask);
                try {
                    String answer = agentLoop.run(principal, lockedTask, userMessage);
                    taskStore.complete(lockedTask);
                    log.info("Agent 返回最终答案 taskId={} answerLength={}",
                            lockedTask.taskId(), answer.length());
                    logTurnMetrics(lockedTask, "SUCCESS", startedAt,
                            initialModelRequests, initialToolCalls, initialToolFailures,
                            initialPromptTokens, initialCompletionTokens, initialTotalTokens,
                            initialUsageReports);
                    return new AgentResult(lockedTask.taskId(), answer);
                } catch (RuntimeException e) {
                    taskStore.fail(lockedTask, e.getMessage());
                    logTurnMetrics(lockedTask, "FAILED", startedAt,
                            initialModelRequests, initialToolCalls, initialToolFailures,
                            initialPromptTokens, initialCompletionTokens, initialTotalTokens,
                            initialUsageReports);
                    throw e;
                }
            });
            log.info("Turn 正常结束 taskId={} elapsedMs={}", taskId, elapsedMillis(startedAt));
            return result;
        } catch (RuntimeException e) {
            if (e instanceof TaskStore.UnknownTaskException
                    || e instanceof TaskStore.TaskAccessDeniedException) {
                log.warn("Turn 异常结束 taskId={} elapsedMs={} exceptionType={}",
                        taskId, elapsedMillis(startedAt), e.getClass().getSimpleName());
            } else {
                log.error("Turn 异常结束 taskId={} elapsedMs={} exceptionType={}",
                        taskId, elapsedMillis(startedAt), e.getClass().getSimpleName());
            }
            throw e;
        } finally {
            MDC.remove("taskId");
        }
    }

    private long elapsedMillis(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000;
    }

    private void logTurnMetrics(
            TaskState task,
            String outcome,
            long startedAt,
            int initialModelRequests,
            int initialToolCalls,
            int initialToolFailures,
            long initialPromptTokens,
            long initialCompletionTokens,
            long initialTotalTokens,
            int initialUsageReports) {
        log.info("Turn 指标 outcome={} modelCalls={} toolCalls={} toolFailures={} "
                        + "usageReports={} promptTokens={} completionTokens={} totalTokens={} elapsedMs={}",
                outcome,
                task.modelRequestCount() - initialModelRequests,
                task.toolCallCount() - initialToolCalls,
                task.toolFailureCount() - initialToolFailures,
                task.modelUsageReportCount() - initialUsageReports,
                task.promptTokenCount() - initialPromptTokens,
                task.completionTokenCount() - initialCompletionTokens,
                task.totalTokenCount() - initialTotalTokens,
                elapsedMillis(startedAt));
    }

    public record AgentResult(String taskId, String answer) {
    }
}
