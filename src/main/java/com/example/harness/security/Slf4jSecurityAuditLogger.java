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
        if (event.authorized()) {
            log.info("decision=ALLOW principal={} tool={} datasource={} requestId={} operation={} "
                            + "policyVersion={} timestamp={}",
                    event.principalId(), event.toolName(), event.dataSourceId(), event.requestId(),
                    event.operationKind(), event.policyVersion(), event.timestamp());
        } else {
            log.warn("decision=DENY principal={} tool={} datasource={} requestId={} operation={} "
                            + "policyVersion={} errorCode={} timestamp={}",
                    event.principalId(), event.toolName(), event.dataSourceId(), event.requestId(),
                    event.operationKind(), event.policyVersion(), event.errorCode(), event.timestamp());
        }
    }
}
