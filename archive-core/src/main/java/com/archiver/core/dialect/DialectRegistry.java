package com.archiver.core.dialect;

import com.archiver.core.spi.DbDialect;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.Locale;

/**
 * 方言注册表：按 JDBC URL 前缀识别方言。
 *
 * <p><b>URL 前缀优先于 {@code DatabaseProductName}</b>，原因：
 * <ul>
 *   <li>OceanBase MySQL 模式的产品名可能返回 {@code "MySQL"}；</li>
 *   <li>openGauss 5.x 起使用 PG 兼容驱动，产品名可能返回 {@code "PostgreSQL"}；</li>
 *   <li>达梦与某些版本的 OB 在产品名上会互相混淆。</li>
 * </ul>
 */
public final class DialectRegistry {

    private DialectRegistry() {}

    /**
     * 按连接自动识别方言。
     *
     * @param connection 已建立的连接（用于探测兼容模式）
     */
    public static DbDialect detect(Connection connection) {
        String url = urlOf(connection);
        String product = productOf(connection);

        if (url.startsWith("jdbc:dm:") || product.contains("dm dbms") || product.contains("dameng")) {
            return new DmDialect();
        }
        if (url.startsWith("jdbc:kingbase8:") || product.contains("kingbase")) {
            return new KingbaseDialect(probeKingbaseMode(connection));
        }
        if (url.startsWith("jdbc:oceanbase:")) {
            // urlOf() 已对 URL 做 toLowerCase，这里也必须全小写匹配，
            // 否则 OB_USER_MODE=oracle 永远识别不出，OceanBase Oracle 模式
            // 会被错分派到 MySqlDialect（反引号 + ON DUPLICATE KEY 语法错误）。
            boolean oracleMode = oceanBaseOracleMode(url);
            return new OceanBaseDialect(oracleMode);
        }
        if (url.startsWith("jdbc:mysql:")) {
            return new MySqlDialect();
        }
        if (url.startsWith("jdbc:postgresql:") || url.startsWith("jdbc:opengauss:")
                || url.startsWith("jdbc:highgo:")) {
            return new PostgresDialect();
        }
        if (url.startsWith("jdbc:sqlite:")) {
            return new SqliteDialect();
        }
        if (product.contains("postgresql")) {
            return new PostgresDialect();
        }
        if (product.contains("mysql")) {
            return new MySqlDialect();
        }
        throw new DialectException("不支持的数据库类型，无法识别方言: product=" + product + " url=" + url);
    }

    /** 按显式类型名获取方言。 */
    public static DbDialect byName(String type) {
        if (type == null) throw new DialectException("数据库类型不能为空");
        return switch (type.toLowerCase(Locale.ROOT)) {
            case "dm" -> new DmDialect();
            case "kingbase" -> new KingbaseDialect(null);
            case "ob-mysql", "oceanbase-mysql" -> new OceanBaseDialect(false);
            case "ob-oracle", "oceanbase-oracle" -> new OceanBaseDialect(true);
            case "mysql" -> new MySqlDialect();
            case "postgresql", "pg", "opengauss", "highgo" -> new PostgresDialect();
            case "sqlite" -> new SqliteDialect();
            default -> throw new DialectException("不支持的数据库类型: " + type);
        };
    }

    /** 支持的类型名清单。 */
    public static String[] supportedTypes() {
        return new String[]{"dm", "kingbase", "ob-mysql", "ob-oracle", "mysql", "postgresql"};
    }

    private static String probeKingbaseMode(Connection connection) {
        try {
            return KingbaseDialect.probeMode(connection);
        } catch (Exception e) {
            return null;
        }
    }

    /** 判断 OceanBase URL 是否声明了 Oracle 兼容模式（大小写不敏感）。 */
    static boolean oceanBaseOracleMode(String url) {
        if (url == null) return false;
        return url.toLowerCase(Locale.ROOT).contains("ob_user_mode=oracle");
    }

    private static String urlOf(Connection connection) {
        try {
            DatabaseMetaData md = connection.getMetaData();
            String url = md.getURL();
            return url == null ? "" : url.toLowerCase(Locale.ROOT);
        } catch (SQLException e) {
            return "";
        }
    }

    private static String productOf(Connection connection) {
        try {
            String p = connection.getMetaData().getDatabaseProductName();
            return p == null ? "" : p.toLowerCase(Locale.ROOT);
        } catch (SQLException e) {
            return "";
        }
    }
}
