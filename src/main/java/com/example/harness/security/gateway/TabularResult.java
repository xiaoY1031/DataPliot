package com.example.harness.security.gateway;

import java.util.Objects;

/** 已完成行数、字段长度和结果字节限制的表格 JSON。 */
public record TabularResult(String json) {

    public TabularResult {
        Objects.requireNonNull(json, "json");
    }
}
