package com.example.harness.security.gateway;

import java.util.Objects;

/** Gateway 的协议无关结果，不依赖 Agent Tool 返回类型。 */
public record GatewayResult<T>(
        boolean success,
        T value,
        String errorCode,
        String message) {

    public GatewayResult {
        if (success) {
            Objects.requireNonNull(value, "value");
            errorCode = null;
            message = null;
        } else {
            value = null;
            if (errorCode == null || errorCode.isBlank()) {
                throw new IllegalArgumentException("失败结果必须包含稳定错误码");
            }
            message = message == null ? "" : message;
        }
    }

    public static <T> GatewayResult<T> success(T value) {
        return new GatewayResult<>(true, value, null, null);
    }

    public static <T> GatewayResult<T> failure(String errorCode, String message) {
        return new GatewayResult<>(false, null, errorCode, message);
    }
}
