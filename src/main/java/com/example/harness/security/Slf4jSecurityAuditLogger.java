package com.example.harness.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** 当前阶段的结构化日志审计实现；不记录参数、SQL 或结果数据。 */
@Component
public class Slf4jSecurityAuditLogger implements SecurityAuditLogger {

    private static final Logger log = LoggerFactory.getLogger("SECURITY_AUDIT");

    @Override
    public void record(SecurityAuditEvent event) {
        switch (event.outcome()) {
            case ALLOWED -> log.info(
                    "outcome=ALLOWED principal={} tool={} datasource={} taskId={} toolCallId={} requestId={} "
                            + "stage={} operation={} "
                            + "policyVersion={} snapshotId={} timestamp={}",
                    event.principalId(), event.toolName(), event.dataSourceId(), event.taskId(),
                    event.toolCallId(), event.requestId(), event.stage(), event.operationKind(),
                    event.policyVersion(), event.snapshotId(), event.timestamp());
            case DENIED -> log.warn(
                    "outcome=DENIED principal={} tool={} datasource={} taskId={} toolCallId={} requestId={} "
                            + "stage={} operation={} "
                            + "policyVersion={} snapshotId={} errorCode={} timestamp={}",
                    event.principalId(), event.toolName(), event.dataSourceId(), event.taskId(),
                    event.toolCallId(), event.requestId(), event.stage(), event.operationKind(),
                    event.policyVersion(), event.snapshotId(), event.errorCode(), event.timestamp());
            case EXECUTION_FAILED -> log.warn(
                    "outcome=EXECUTION_FAILED principal={} tool={} datasource={} taskId={} "
                            + "toolCallId={} requestId={} stage={} operation={} policyVersion={} snapshotId={} "
                            + "errorCode={} timestamp={}",
                    event.principalId(), event.toolName(), event.dataSourceId(), event.taskId(),
                    event.toolCallId(), event.requestId(), event.stage(), event.operationKind(),
                    event.policyVersion(), event.snapshotId(), event.errorCode(), event.timestamp());
        }
    }

    @Override
    public void recordArtifact(ArtifactSecurityAuditEvent event) {
        switch (event.outcome()) {
            case ALLOWED -> log.info(
                    "outcome=ALLOWED resourceType=ARTIFACT artifactId={} principal={} taskId={} "
                            + "requestId={} operation={} timestamp={}",
                    event.artifactId(), event.principalId(), event.taskId(), event.requestId(),
                    event.operation(), event.timestamp());
            case DENIED -> log.warn(
                    "outcome=DENIED resourceType=ARTIFACT artifactId={} principal={} taskId={} "
                            + "requestId={} operation={} errorCode={} timestamp={}",
                    event.artifactId(), event.principalId(), event.taskId(), event.requestId(),
                    event.operation(), event.errorCode(), event.timestamp());
            case EXECUTION_FAILED -> log.warn(
                    "outcome=EXECUTION_FAILED resourceType=ARTIFACT artifactId={} principal={} "
                            + "taskId={} requestId={} operation={} errorCode={} timestamp={}",
                    event.artifactId(), event.principalId(), event.taskId(), event.requestId(),
                    event.operation(), event.errorCode(), event.timestamp());
        }
    }

    @Override
    public void recordPolicyLoadFailure(PolicyLoadAuditEvent event) {
        log.warn(
                "outcome=POLICY_LOAD_FAILED retainedPolicyVersion={} retainedSnapshotId={} "
                        + "errorCode={} timestamp={}",
                event.retainedPolicyVersion(), event.retainedSnapshotId(),
                event.errorCode(), event.timestamp());
    }
}
