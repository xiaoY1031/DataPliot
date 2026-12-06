package com.example.harness.security.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

/** Gateway 固定的查询结果外壳，调用方不能控制。 */
final class QueryResultSpec {

    private final String rowCountField;
    private final String tableName;
    private final Integer sampleLimit;
    private final List<String> excludedColumns;

    private QueryResultSpec(
            String rowCountField,
            String tableName,
            Integer sampleLimit,
            List<String> excludedColumns) {
        this.rowCountField = rowCountField;
        this.tableName = tableName;
        this.sampleLimit = sampleLimit;
        this.excludedColumns = List.copyOf(excludedColumns);
    }

    static QueryResultSpec standard() {
        return new QueryResultSpec("rowCount", null, null, List.of());
    }

    static QueryResultSpec sample(
            String tableName,
            int sampleLimit,
            List<String> excludedColumns) {
        return new QueryResultSpec(
                "returned_rows", tableName, sampleLimit, excludedColumns);
    }

    String rowCountField() {
        return rowCountField;
    }

    ObjectNode createContent(ObjectMapper objectMapper) {
        ObjectNode content = objectMapper.createObjectNode();
        if (tableName != null) {
            content.put("table_name", tableName);
            content.put("sample_limit", sampleLimit);
            var excluded = content.putArray("excluded_columns");
            for (String column : excludedColumns) {
                ObjectNode item = excluded.addObject();
                item.put("name", column);
                item.put("reason", "DENY");
            }
        }
        return content;
    }
}
