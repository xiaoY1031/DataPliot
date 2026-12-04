package com.example.harness.security.gateway;

import com.example.harness.security.SecurityContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.Map;

/** 将服务端配置的逻辑 ID 映射到应用数据源。 */
@Component
public final class ConfiguredDataSourceRegistry implements DataSourceRegistry {

    private final Map<String, DataSource> dataSources;

    public ConfiguredDataSourceRegistry(
            DataSource dataSource,
            @Value("${datapilot.security.default-data-source-id:default}") String dataSourceId) {
        if (!SecurityContext.isLogicalDataSourceId(dataSourceId)) {
            throw new IllegalArgumentException("默认数据源 ID 必须是逻辑标识符");
        }
        this.dataSources = Map.of(dataSourceId, dataSource);
    }

    @Override
    public boolean contains(String dataSourceId) {
        return dataSources.containsKey(dataSourceId);
    }

    DataSource resolve(String dataSourceId) {
        return dataSources.get(dataSourceId);
    }
}
