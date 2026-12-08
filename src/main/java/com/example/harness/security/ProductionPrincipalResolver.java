package com.example.harness.security;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;

/**
 * Production Profile 唯一允许暴露给应用调用链的 PrincipalResolver。
 *
 * <p>它只适配部署方提供的可信认证来源，不提供默认身份，也不会缓存或跨请求复用 Principal。</p>
 */
@Component
@Primary
@Profile("production")
public final class ProductionPrincipalResolver
        implements PrincipalResolver, SmartInitializingSingleton {

    static final String MISSING_SOURCE_MESSAGE =
            "Production Profile 必须配置且只能配置一个 TrustedPrincipalSource；"
                    + "DataPilot 不会回退到开发身份";
    static final String PROFILE_CONFLICT_MESSAGE =
            "Production Profile 不能与 development Profile 同时启用";
    static final String RESOLVER_CONFLICT_MESSAGE =
            "Production Profile 只能注册 ProductionPrincipalResolver 作为 PrincipalResolver";

    private final TrustedPrincipalSource trustedPrincipalSource;
    private final ListableBeanFactory beanFactory;

    public ProductionPrincipalResolver(
            List<TrustedPrincipalSource> trustedPrincipalSources,
            ListableBeanFactory beanFactory,
            Environment environment) {
        if (environment.acceptsProfiles(Profiles.of("development"))) {
            throw new IllegalStateException(PROFILE_CONFLICT_MESSAGE);
        }
        if (trustedPrincipalSources.size() != 1) {
            throw new IllegalStateException(MISSING_SOURCE_MESSAGE);
        }
        this.trustedPrincipalSource = trustedPrincipalSources.get(0);
        this.beanFactory = beanFactory;
    }

    @Override
    public Principal resolvePrincipal() {
        final String principalId;
        try {
            principalId = trustedPrincipalSource.resolveAuthenticatedPrincipalId();
        } catch (RuntimeException e) {
            throw new SecurityAccessException(SecurityErrorCode.PRINCIPAL_UNKNOWN, e);
        }
        if (principalId == null || principalId.isBlank()) {
            throw new SecurityAccessException(SecurityErrorCode.PRINCIPAL_UNKNOWN);
        }
        return Principal.trusted(principalId);
    }

    /** 启动完成前检查是否有其他 PrincipalResolver 混入生产身份链路。 */
    @Override
    public void afterSingletonsInstantiated() {
        String[] resolverNames = beanFactory.getBeanNamesForType(
                PrincipalResolver.class, false, false);
        if (resolverNames.length != 1
                || !Arrays.asList(resolverNames).contains("productionPrincipalResolver")) {
            throw new IllegalStateException(
                    RESOLVER_CONFLICT_MESSAGE + "，当前 Bean=" + List.of(resolverNames));
        }
    }
}
