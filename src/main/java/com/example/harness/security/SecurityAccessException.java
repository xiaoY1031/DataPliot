package com.example.harness.security;

/** 安全基础设施的失败关闭异常。 */
public class SecurityAccessException extends RuntimeException {

    private final SecurityErrorCode error;

    public SecurityAccessException(SecurityErrorCode error) {
        super(error.publicMessage());
        this.error = error;
    }

    public SecurityAccessException(SecurityErrorCode error, Throwable cause) {
        super(error.publicMessage(), cause);
        this.error = error;
    }

    public SecurityErrorCode error() {
        return error;
    }
}
