package com.example.harness.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 仅用于尚未接入真实认证系统的开发环境。生产环境必须关闭 development 模式并提供可信解析器。
 */
@Component
@Profile("development & !production")
public class DevelopmentPrincipalResolver implements PrincipalResolver {

    private final Principal developmentPrincipal;

    public DevelopmentPrincipalResolver(
            @Value("${datapilot.security.development-principal-id:}") String principalId) {
        if (principalId == null || principalId.isBlank()) {
            throw new SecurityAccessException(SecurityErrorCode.PRINCIPAL_UNKNOWN);
        }
        this.developmentPrincipal = Principal.development(principalId);
    }

    @Override
    public Principal resolvePrincipal() {
        return developmentPrincipal;
    }
}
