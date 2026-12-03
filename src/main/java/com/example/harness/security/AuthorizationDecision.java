package com.example.harness.security;

import java.util.Objects;

/** Tool 或资源策略作出的不可变授权决定。 */
public record AuthorizationDecision(boolean allowed, SecurityErrorCode denialReason) {

    public AuthorizationDecision {
        if (allowed && denialReason != null) {
            throw new IllegalArgumentException("允许决定不能包含拒绝原因");
        }
        if (!allowed) {
            Objects.requireNonNull(denialReason, "denialReason");
        }
    }

    public static AuthorizationDecision allow() {
        return new AuthorizationDecision(true, null);
    }

    public static AuthorizationDecision deny(SecurityErrorCode reason) {
        return new AuthorizationDecision(false, reason);
    }
}
