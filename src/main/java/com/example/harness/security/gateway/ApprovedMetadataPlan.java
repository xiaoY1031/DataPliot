package com.example.harness.security.gateway;

import java.util.Objects;

/** 仅能在 Gateway 包内构造的元数据访问批准对象。 */
final class ApprovedMetadataPlan {

    private final String dataSourceId;
    private final MetadataRequest request;

    ApprovedMetadataPlan(String dataSourceId, MetadataRequest request) {
        this.dataSourceId = Objects.requireNonNull(dataSourceId, "dataSourceId");
        this.request = Objects.requireNonNull(request, "request");
    }

    String dataSourceId() {
        return dataSourceId;
    }

    MetadataRequest request() {
        return request;
    }
}
