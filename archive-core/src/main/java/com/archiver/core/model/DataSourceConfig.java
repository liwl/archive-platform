package com.archiver.core.model;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;

/** 数据源配置（目标业务库连接）。 */
public final class DataSourceConfig {

    @JsonProperty("id")
    private final String id;
    @JsonProperty("name")
    private final String name;
    @JsonProperty("dbType")
    private final String dbType;
    @JsonProperty("jdbcUrl")
    private final String jdbcUrl;
    @JsonProperty("username")
    private final String username;
    @JsonProperty("password")
    private final String password;
    @JsonProperty("passwordReadable")
    private final boolean passwordReadable;
    @JsonProperty("bizSchema")
    private final String bizSchema;
    @JsonProperty("coldSchema")
    private final String coldSchema;
    @JsonProperty("enabled")
    private final boolean enabled;
    @JsonProperty("createdAt")
    private final Instant createdAt;

    public DataSourceConfig(String id, String name, String dbType, String jdbcUrl, String username,
                            String password, String bizSchema, String coldSchema, boolean enabled,
                            Instant createdAt) {
        this(id, name, dbType, jdbcUrl, username, password, true, bizSchema, coldSchema, enabled, createdAt);
    }

    public DataSourceConfig(String id, String name, String dbType, String jdbcUrl, String username,
                            String password, boolean passwordReadable, String bizSchema, String coldSchema,
                            boolean enabled, Instant createdAt) {
        this.id = id;
        this.name = name;
        this.dbType = dbType;
        this.jdbcUrl = jdbcUrl;
        this.username = username;
        this.password = password;
        this.passwordReadable = passwordReadable;
        this.bizSchema = bizSchema;
        this.coldSchema = coldSchema;
        this.enabled = enabled;
        this.createdAt = createdAt;
    }

    public String id() { return id; }
    public String name() { return name; }
    public String dbType() { return dbType; }
    public String jdbcUrl() { return jdbcUrl; }
    public String username() { return username; }
    public String password() { return password; }

    /** 密码是否可解密取回。false 表示密钥不匹配，需重新录入密码。 */
    public boolean passwordReadable() { return passwordReadable; }
    public String bizSchema() { return bizSchema; }
    public String coldSchema() { return coldSchema; }
    public boolean enabled() { return enabled; }
    public Instant createdAt() { return createdAt; }

    /** 脱敏副本，用于控制台展示。 */
    public DataSourceConfig masked() {
        String p = password == null || password.isEmpty() ? "" : MASK;
        return new DataSourceConfig(id, name, dbType, jdbcUrl, username, p, passwordReadable,
                bizSchema, coldSchema, enabled, createdAt);
    }

    /**
     * 脱敏占位符。
     *
     * <p>它<b>只是展示用的</b>：任何情况下都不能被当作真实密码写库或发给数据库。
     * 把占位符当成密码发出去，只会得到误导性的「Access denied (using password: YES)」。
     */
    public static final String MASK = "********";

    public static Builder builder() { return new Builder(); }

    public static final class Builder {
        private String id;
        private String name;
        private String dbType;
        private String jdbcUrl;
        private String username;
        private String password;
        private boolean passwordReadable = true;
        private String bizSchema;
        private String coldSchema = "ARC_COLD";
        private boolean enabled = true;
        private Instant createdAt;

        public Builder id(String v) { this.id = v; return this; }
        public Builder name(String v) { this.name = v; return this; }
        public Builder dbType(String v) { this.dbType = v; return this; }
        public Builder jdbcUrl(String v) { this.jdbcUrl = v; return this; }
        public Builder username(String v) { this.username = v; return this; }
        public Builder password(String v) { this.password = v; return this; }

        /** 密码是否可解密取回（用于列表页提示）。 */
        public Builder passwordReadable(boolean v) { this.passwordReadable = v; return this; }
        public Builder bizSchema(String v) { this.bizSchema = v; return this; }
        public Builder coldSchema(String v) { this.coldSchema = v; return this; }
        public Builder enabled(boolean v) { this.enabled = v; return this; }
        public Builder createdAt(Instant v) { this.createdAt = v; return this; }

        public DataSourceConfig build() {
            if (id == null || id.isBlank()) throw new IllegalStateException("数据源 ID 不能为空");
            if (jdbcUrl == null || jdbcUrl.isBlank()) throw new IllegalStateException("JDBC URL 不能为空");
            return new DataSourceConfig(id, name, dbType, jdbcUrl, username, password, passwordReadable,
                    bizSchema, coldSchema, enabled, createdAt);
        }
    }
}
