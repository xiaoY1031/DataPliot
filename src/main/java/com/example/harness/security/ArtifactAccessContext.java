package com.example.harness.security;

import java.util.UUID;

/** 单次 Artifact 下载使用的服务端上下文；requestId 只能在服务端生成。 */
public final class ArtifactAccessContext {

    private final Principal principal;
    private final String requestId;

    private ArtifactAccessContext(Principal principal) {
        this.principal = principal;
        this.requestId = UUID.randomUUID().toString();
    }

    public static ArtifactAccessContext authenticated(Principal principal) {
        if (principal == null) {
            throw new IllegalArgumentException("principal 不能为空");
        }
        return new ArtifactAccessContext(principal);
    }

    /** 身份解析失败时仍生成服务端 requestId，供拒绝事件关联。 */
    public static ArtifactAccessContext unresolved() {
        return new ArtifactAccessContext(null);
    }

    public Principal principal() {
        return principal;
    }

    public String requestId() {
        return requestId;
    }
}
