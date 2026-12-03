package com.example.harness.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** 只使用服务端可信信息创建安全上下文。 */
@Component
public class SecurityContextFactory {

    private final String defaultDataSourceId;

    public SecurityContextFactory(
            @Value("${datapilot.security.default-data-source-id:}") String defaultDataSourceId) {
        if (!SecurityContext.isLogicalDataSourceId(defaultDataSourceId)) {
            throw new IllegalArgumentException("默认 DataSourceId 必须是逻辑标识符");
        }
        this.defaultDataSourceId = defaultDataSourceId;
    }

    public SecurityContext create(Principal principal, String toolName, String taskId) {
        if (principal == null) {
            throw new SecurityAccessException(SecurityErrorCode.CONTEXT_REQUIRED);
        }
        return new SecurityContext(
                principal,
                toolName,
                defaultDataSourceId,
                taskId,
                UUID.randomUUID().toString());
    }
}
