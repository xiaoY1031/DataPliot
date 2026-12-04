package com.example.harness.security.gateway;

/** 明确的 SQL 业务请求；数据源和资源限制均不由调用方指定。 */
public record SqlQueryRequest(String sql) {
}
