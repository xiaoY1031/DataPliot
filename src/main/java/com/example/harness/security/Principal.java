package com.example.harness.security;

import java.util.Objects;

/** 由可信服务端身份解析器创建的调用主体。 */
public final class Principal {

    public enum IdentitySource {
        DEVELOPMENT,
        TRUSTED_AUTHENTICATION
    }

    private final String id;
    private final IdentitySource identitySource;

    private Principal(String id, IdentitySource identitySource) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Principal id 不能为空");
        }
        this.id = id;
        this.identitySource = Objects.requireNonNull(identitySource, "identitySource");
    }

    static Principal development(String id) {
        return new Principal(id, IdentitySource.DEVELOPMENT);
    }

    static Principal trusted(String id) {
        return new Principal(id, IdentitySource.TRUSTED_AUTHENTICATION);
    }

    public String id() {
        return id;
    }

    public IdentitySource identitySource() {
        return identitySource;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Principal principal
                && id.equals(principal.id)
                && identitySource == principal.identitySource;
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, identitySource);
    }

    @Override
    public String toString() {
        return "Principal[id=" + id + ", identitySource=" + identitySource + "]";
    }
}
