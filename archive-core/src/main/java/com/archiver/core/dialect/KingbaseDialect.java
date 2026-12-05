package com.archiver.core.dialect;

import com.archiver.core.spi.DbDialect;
import com.archiver.core.spi.TableMeta;
import com.archiver.core.spi.UpsertStyle;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * 人大金仓 KingbaseES 方言。
 *
 * <p>KES V9 支持 Oracle / PG / MySQL 三种兼容模式，<b>方言选择必须依赖实际模式</b>，
 * 不能只看 JDBC URL。因此本类根据 {@code SHOW DATABASE_MODE} 的结果分派到
 * 对应的 Oracle 族或 PG 族实现。
 */
public class KingbaseDialect extends AbstractDialect {

    private final DbDialect delegate;

    public KingbaseDialect() {
        this(null);
    }

    /** @param compatMode 已探测的模式（ORACLE / PG / MYSQL），null 表示运行时探测 */
    public KingbaseDialect(String compatMode) {
        this.delegate = createDelegate(compatMode);
    }

    private static DbDialect createDelegate(String compatMode) {
        String mode = compatMode == null ? "" : compatMode.toUpperCase(java.util.Locale.ROOT);
        if (mode.startsWith("PG") || mode.startsWith("POSTGRES")) {
            return new PostgresDialect();
        }
        if (mode.startsWith("MYSQL")) {
            return new MySqlDialect();
        }
        // Oracle 模式与默认模式均走 Oracle 族
        return new OracleFamilyDialect(true) {
            @Override
            public String name() { return "kingbase"; }

            @Override
            public String displayName() { return "人大金仓 KingbaseES V9"; }
        };
    }

    /** 探测兼容模式。 */
    public static String probeMode(Connection connection) {
        try (java.sql.Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery("SHOW DATABASE_MODE")) {
            if (rs.next()) {
                return rs.getString(1);
            }
        } catch (SQLException e) {
            return null;
        }
        return null;
    }

    @Override
    public String detectCompatMode(Connection connection) {
        return probeMode(connection);
    }

    // ── 全部委托给具体模式方言 ────────────────────────────────────────────

    @Override public String name() { return "kingbase"; }
    @Override public String displayName() { return "人大金仓 KingbaseES V9"; }
    @Override public String quoteChar() { return delegate.quoteChar(); }
    @Override public TableMeta inspect(Connection c, String s, String t) { return delegate.inspect(c, s, t); }
    @Override public java.util.List<TableMeta> listTables(Connection c, String s) { return delegate.listTables(c, s); }
    @Override public String buildCreateSchemaSql(Connection c, String s) { return delegate.buildCreateSchemaSql(c, s); }
    @Override public String buildCreateColdTableSql(TableMeta m, String cs, String ct,
                                                    java.util.Map<String, String> e) {
        return delegate.buildCreateColdTableSql(m, cs, ct, e);
    }
    @Override public String buildCreateIndexSql(String s, String t, String i, java.util.List<String> c, boolean u) {
        return delegate.buildCreateIndexSql(s, t, i, c, u);
    }
    @Override public java.util.List<SqlStatement> buildUpsertCopySql(TableMeta m, String cs, String ct,
                                                                 java.util.List<String> cl,
                                                                 java.util.List<String> ec, String hw) {
        return delegate.buildUpsertCopySql(m, cs, ct, cl, ec, hw);
    }
    @Override public java.util.List<SqlStatement> buildVerifySetDiffSqls(TableMeta m, String cs, String ct,
                                                                         java.util.List<String> cl, String hw, String cw) {
        return delegate.buildVerifySetDiffSqls(m, cs, ct, cl, hw, cw);
    }
    @Override public String buildSelectByPkSql(TableMeta m, String cs, String ct, java.util.List<String> cl) {
        return delegate.buildSelectByPkSql(m, cs, ct, cl);
    }
    @Override public String buildSampleRowsSql(TableMeta m, java.util.List<String> cl, String hw, int l) {
        return delegate.buildSampleRowsSql(m, cl, hw, l);
    }
    @Override public String buildDeleteSql(TableMeta m, String hw) { return delegate.buildDeleteSql(m, hw); }
    @Override public String buildCountSql(String s, String t, String w) { return delegate.buildCountSql(s, t, w); }
    @Override public boolean supportsLobInSetOp() { return delegate.supportsLobInSetOp(); }
    @Override public boolean supportsSkipLocked() { return delegate.supportsSkipLocked(); }
    @Override public UpsertStyle upsertStyle() { return delegate.upsertStyle(); }
    @Override public String setDifferenceSyntax() { return delegate.setDifferenceSyntax(); }
    @Override public String schemaConcept() { return delegate.schemaConcept(); }
}
