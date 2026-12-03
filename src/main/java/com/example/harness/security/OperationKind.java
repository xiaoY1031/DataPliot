package com.example.harness.security;

/** 可精确授权的安全操作；后续阶段可增加 SQL、元数据、样本读取等操作。 */
public enum OperationKind {
    TOOL_EXECUTE,
    SQL_QUERY,
    METADATA_READ,
    SAMPLE_READ,
    PYTHON_ANALYSIS,
    CHART_RENDER
}
