package com.example.harness.security;

/** 从可信服务端请求环境中解析调用主体，禁止从 Tool arguments 解析身份。 */
public interface PrincipalResolver {

    Principal resolvePrincipal();
}
