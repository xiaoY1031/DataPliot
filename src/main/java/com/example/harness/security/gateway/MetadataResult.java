package com.example.harness.security.gateway;

import java.util.Objects;

/** 元数据读取的协议无关 JSON 结果。 */
public record MetadataResult(String json) {

    public MetadataResult {
        Objects.requireNonNull(json, "json");
    }
}
