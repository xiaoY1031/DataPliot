package com.example.harness.security.gateway;

/** 明确的 SQL 业务请求；数据源和资源限制均不由调用方指定。 */
public final class SqlQueryRequest {

    enum Kind {
        AD_HOC,
        TABLE_SAMPLE
    }

    private final Kind kind;
    private final String sql;
    private final String tableName;
    private final int sampleLimit;

    public SqlQueryRequest(String sql) {
        this(Kind.AD_HOC, sql, null, 0);
    }

    private SqlQueryRequest(Kind kind, String sql, String tableName, int sampleLimit) {
        this.kind = kind;
        this.sql = sql;
        this.tableName = tableName;
        this.sampleLimit = sampleLimit;
    }

    public static SqlQueryRequest tableSample(String tableName, int limit) {
        return new SqlQueryRequest(Kind.TABLE_SAMPLE, null, tableName, limit);
    }

    Kind kind() {
        return kind;
    }

    public String sql() {
        return sql;
    }

    public String tableName() {
        return tableName;
    }

    public int sampleLimit() {
        return sampleLimit;
    }
}
