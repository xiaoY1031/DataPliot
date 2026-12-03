package com.example.harness.security;

/** 由受信任策略文件声明的不可变策略版本。 */
public record PolicyVersion(String value) {

    public PolicyVersion {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("PolicyVersion 不能为空");
        }
    }
}
