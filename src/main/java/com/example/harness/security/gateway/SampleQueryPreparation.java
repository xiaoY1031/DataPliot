package com.example.harness.security.gateway;

import java.util.List;

/** 由受控数据库元数据生成的样本 SQL 与输出元信息。 */
record SampleQueryPreparation(
        String tableName,
        String sql,
        int limit,
        List<String> excludedColumns) {

    SampleQueryPreparation {
        excludedColumns = List.copyOf(excludedColumns);
    }
}
