package com.example.harness.security;

/**
 * 生产身份认证系统的最小接入边界。
 *
 * <p>实现必须从已经完成认证的服务端安全上下文解析主体标识，不得直接信任普通请求参数、
 * 未验证的 HTTP Header 或模型生成内容。DataPilot 本身不在该接口中实现 JWT、OAuth2 等认证协议。</p>
 */
@FunctionalInterface
public interface TrustedPrincipalSource {

    String resolveAuthenticatedPrincipalId();
}
