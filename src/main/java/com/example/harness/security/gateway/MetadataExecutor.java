package com.example.harness.security.gateway;

/** 只执行 Gateway 包内批准的元数据访问，不承担授权、策略或审计。 */
public interface MetadataExecutor {

    GatewayResult<MetadataResult> execute(ApprovedMetadataPlan plan);

    GatewayResult<SampleQueryPreparation> prepareSample(ApprovedSamplePlan plan);
}
