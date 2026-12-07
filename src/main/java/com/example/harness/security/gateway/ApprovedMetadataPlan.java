package com.example.harness.security.gateway;

import com.example.harness.security.PolicyVersion;
import com.example.harness.security.SnapshotId;

import java.util.Objects;

/** 仅能在 Gateway 包内构造的元数据访问批准对象。 */
final class ApprovedMetadataPlan {

    private final String dataSourceId;
    private final PolicyVersion policyVersion;
    private final SnapshotId snapshotId;
    private final MetadataRequest request;

    ApprovedMetadataPlan(
            String dataSourceId,
            PolicyVersion policyVersion,
            SnapshotId snapshotId,
            MetadataRequest request) {
        this.dataSourceId = Objects.requireNonNull(dataSourceId, "dataSourceId");
        this.policyVersion = Objects.requireNonNull(policyVersion, "policyVersion");
        this.snapshotId = Objects.requireNonNull(snapshotId, "snapshotId");
        this.request = Objects.requireNonNull(request, "request");
    }

    String dataSourceId() {
        return dataSourceId;
    }

    PolicyVersion policyVersion() {
        return policyVersion;
    }

    SnapshotId snapshotId() {
        return snapshotId;
    }

    MetadataRequest request() {
        return request;
    }
}
