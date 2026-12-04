package com.example.harness.security.gateway;

/** 只暴露逻辑数据源存在性，不向调用方提供 JDBC URL 或 DataSource。 */
public interface DataSourceRegistry {

    boolean contains(String dataSourceId);
}
