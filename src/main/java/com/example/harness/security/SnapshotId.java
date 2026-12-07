package com.example.harness.security;

import java.util.regex.Pattern;

/** 由实际生效策略内容计算得到的不可变 SHA-256 身份。 */
public record SnapshotId(String value) {

    private static final Pattern FORMAT = Pattern.compile("sha256:[0-9a-f]{64}");

    public SnapshotId {
        if (value == null || !FORMAT.matcher(value).matches()) {
            throw new IllegalArgumentException("SnapshotId 必须是 sha256:<64位小写十六进制摘要>");
        }
    }
}
