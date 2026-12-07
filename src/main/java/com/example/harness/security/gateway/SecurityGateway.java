package com.example.harness.security.gateway;

import com.example.harness.security.SecurityContext;

/** 协议无关的数据库安全执行入口。 */
public interface SecurityGateway {

    GatewayResult<TabularResult> executeSql(
            SecurityContext context,
            SqlQueryRequest request);

    GatewayResult<AnalysisDataset> executeAnalysisSql(
            SecurityContext context,
            AnalysisQueryRequest request);

    GatewayResult<MetadataResult> readMetadata(
            SecurityContext context,
            MetadataRequest request);
}
