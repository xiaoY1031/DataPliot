package com.example.harness.security.gateway;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 明确的元数据业务请求，不包含连接信息或授权信息。 */
public record MetadataRequest(
        Type type,
        String tableName,
        List<String> keywords) {

    public MetadataRequest {
        keywords = keywords == null
                ? List.of()
                : Collections.unmodifiableList(new ArrayList<>(keywords));
    }

    public static MetadataRequest listTables() {
        return new MetadataRequest(Type.LIST_TABLES, null, List.of());
    }

    public static MetadataRequest describeTable(String tableName) {
        return new MetadataRequest(Type.DESCRIBE_TABLE, tableName, List.of());
    }

    public static MetadataRequest searchSchema(List<String> keywords) {
        return new MetadataRequest(Type.SEARCH_SCHEMA, null, keywords);
    }

    public enum Type {
        LIST_TABLES("list_tables"),
        DESCRIBE_TABLE("describe_table"),
        SEARCH_SCHEMA("search_schema");

        private final String toolName;

        Type(String toolName) {
            this.toolName = toolName;
        }

        String toolName() {
            return toolName;
        }
    }
}
