package com.archiver.core.dialect;

import com.archiver.core.spi.DbDialect;
import com.archiver.core.spi.TableMeta;
import com.archiver.core.spi.UpsertStyle;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

/**
 * OceanBase 方言。按部署模式分派到 MySQL 族或 Oracle 族实现。
 *
 * <p>判定依据：JDBC URL 的 {@code OB_USER_MODE} 参数。
 * MySQL 模式下 schema 即 database；Oracle 模式下 schema 即 user。
 */
public class OceanBaseDialect extends AbstractDialect {

    private final DbDialect delegate;

    public OceanBaseDialect(boolean oracleMode) {
        this.delegate = oracleMode
                ? new OracleFamilyDialect(true) {
                    @Override public String name() { return "oceanbase-oracle"; }
                    @Override public String displayName() { return "OceanBase (Oracle 模式)"; }
                }
                : new MySqlDialect() {
                    @Override public String name() { return "oceanbase-mysql"; }
                    @Override public String displayName() { return "OceanBase (MySQL 模式)"; }
                };
    }

    @Override
    public String name() { return delegate.name(); }

    @Override
    public String displayName() { return delegate.displayName(); }

    @Override
    public String quoteChar() { return delegate.quoteChar(); }

    @Override
    public TableMeta inspect(Connection c, String s, String t) { return delegate.inspect(c, s, t); }

    @Override
    public List<TableMeta> listTables(Connection c, String s) { return delegate.listTables(c, s); }

    @Override
    public String buildCreateSchemaSql(Connection c, String s) { return delegate.buildCreateSchemaSql(c, s); }

    @Override
    public String buildCreateColdTableSql(TableMeta m, String cs, String ct, Map<String, String> e) {
        return delegate.buildCreateColdTableSql(m, cs, ct, e);
    }

    @Override
    public String buildCreateIndexSql(String s, String t, String i, List<String> c, boolean u) {
        return delegate.buildCreateIndexSql(s, t, i, c, u);
    }

    @Override
    public List<SqlStatement> buildUpsertCopySql(TableMeta m, String cs, String ct, List<String> cl,
                                              List<String> ec, String hw) {
        return delegate.buildUpsertCopySql(m, cs, ct, cl, ec, hw);
    }

    @Override
    public List<SqlStatement> buildVerifySetDiffSqls(TableMeta m, String cs, String ct,
                                                     List<String> cl, String hw, String cw) {
        return delegate.buildVerifySetDiffSqls(m, cs, ct, cl, hw, cw);
    }

    @Override
    public String buildSelectByPkSql(TableMeta m, String cs, String ct, List<String> cl) {
        return delegate.buildSelectByPkSql(m, cs, ct, cl);
    }

    @Override
    public String buildSampleRowsSql(TableMeta m, List<String> cl, String hw, int l) {
        return delegate.buildSampleRowsSql(m, cl, hw, l);
    }

    @Override
    public String buildDeleteSql(TableMeta m, String hw) { return delegate.buildDeleteSql(m, hw); }

    @Override
    public String buildCountSql(String s, String t, String w) { return delegate.buildCountSql(s, t, w); }

    @Override
    public boolean supportsLobInSetOp() { return delegate.supportsLobInSetOp(); }

    @Override
    public boolean supportsSkipLocked() { return delegate.supportsSkipLocked(); }

    @Override
    public UpsertStyle upsertStyle() { return delegate.upsertStyle(); }

    @Override
    public String setDifferenceSyntax() { return delegate.setDifferenceSyntax(); }

    @Override
    public String schemaConcept() { return delegate.schemaConcept(); }
}
