package com.archiver.console;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 归档控制台配置。 */
@ConfigurationProperties(prefix = "archiving")
public class ArchiveProperties {

    private final Storage storage = new Storage();
    private final Scheduler scheduler = new Scheduler();
    private final Console console = new Console();
    private final Security security = new Security();

    public Storage getStorage() { return storage; }
    public Scheduler getScheduler() { return scheduler; }
    public Console getConsole() { return console; }
    public Security getSecurity() { return security; }

    /** 存储配置。 */
    public static class Storage {
        /** SQLite 文件路径。 */
        private String path = "./data/archive.db";
        /** 密码加密密钥（Base64，32 字节）。未配置则用进程级随机密钥。 */
        private String secretKey;

        public String getPath() { return path; }
        public void setPath(String path) { this.path = path; }
        public String getSecretKey() { return secretKey; }
        public void setSecretKey(String secretKey) { this.secretKey = secretKey; }
    }

    /** 调度配置。 */
    public static class Scheduler {
        private boolean enabled = true;
        /** 调度扫描间隔（毫秒）。 */
        private long scanIntervalMs = 30_000;
        /** 单次任务的分片超时阈值（毫秒），超过视为僵死。 */
        private long chunkStaleMs = 300_000;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public long getScanIntervalMs() { return scanIntervalMs; }
        public void setScanIntervalMs(long v) { this.scanIntervalMs = v; }
        public long getChunkStaleMs() { return chunkStaleMs; }
        public void setChunkStaleMs(long v) { this.chunkStaleMs = v; }
    }

    /** 控制台配置。 */
    public static class Console {
        private boolean enabled = true;
        /** 日志保留天数。 */
        private int logRetentionDays = 30;
        /** 单页最大条数。 */
        private int maxRowsPerPage = 200;
        /** 确认令牌有效期（秒）。 */
        private int confirmTokenTtlSeconds = 300;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getLogRetentionDays() { return logRetentionDays; }
        public void setLogRetentionDays(int v) { this.logRetentionDays = v; }
        public int getMaxRowsPerPage() { return maxRowsPerPage; }
        public void setMaxRowsPerPage(int v) { this.maxRowsPerPage = v; }
        public int getConfirmTokenTtlSeconds() { return confirmTokenTtlSeconds; }
        public void setConfirmTokenTtlSeconds(int v) { this.confirmTokenTtlSeconds = v; }
    }

    /** 安全配置。 */
    public static class Security {
        private boolean enabled = true;
        /** 控制台账号（明文，仅用于内网受控环境）。 */
        private String adminUser = "admin";
        private String adminPassword = "admin123";
        private String viewerUser = "viewer";
        private String viewerPassword = "viewer123";
        /** 允许跨源访问 /api 的前端来源；默认空 = 仅同源部署，不开放 CORS。 */
        private java.util.List<String> allowedOrigins = java.util.List.of();

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getAdminUser() { return adminUser; }
        public void setAdminUser(String v) { this.adminUser = v; }
        public String getAdminPassword() { return adminPassword; }
        public void setAdminPassword(String v) { this.adminPassword = v; }
        public String getViewerUser() { return viewerUser; }
        public void setViewerUser(String v) { this.viewerUser = v; }
        public String getViewerPassword() { return viewerPassword; }
        public void setViewerPassword(String v) { this.viewerPassword = v; }
        public java.util.List<String> getAllowedOrigins() { return allowedOrigins; }
        public void setAllowedOrigins(java.util.List<String> v) { this.allowedOrigins = v; }
    }
}
