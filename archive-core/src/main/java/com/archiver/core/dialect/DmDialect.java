package com.archiver.core.dialect;

import com.archiver.core.spi.TableMeta;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * 达梦 DM8 方言。
 *
 * <p>DM8 与 Oracle 高度兼容，但 {@code MERGE INTO} 存在语义限制
 * （{@code ON} 子句不支持子查询、{@code UPDATE} 子句不能引用 {@code INSERT} 分支值、
 * {@code USING} 为复杂视图时优化器可能拒绝执行），因此本方言默认使用<b>两步法</b>。
 */
public class DmDialect extends OracleFamilyDialect {

    public DmDialect() {
        super(false);
    }

    @Override
    public String name() { return "dm"; }

    @Override
    public String displayName() { return "达梦 DM8"; }

    @Override
    public String buildCreateSchemaSql(Connection connection, String schema) {
        // DM8 的 schema 即用户，需先建用户再建 schema
        return "CREATE SCHEMA " + quoteIdentifier(schema) + " AUTHORIZATION " + quoteIdentifier(schema);
    }

    @Override
    protected String columnDdlType(TableMeta.ColumnMeta cm) {
        // DM8 使用 VARCHAR 而非 VARCHAR2
        return switch (cm.jdbcType()) {
            case java.sql.Types.CLOB, java.sql.Types.LONGVARCHAR, java.sql.Types.NCLOB -> "CLOB";
            case java.sql.Types.BLOB, java.sql.Types.LONGVARBINARY -> "BLOB";
            case java.sql.Types.DECIMAL, java.sql.Types.NUMERIC ->
                    "DECIMAL(" + Math.max(cm.size(), 1) + "," + Math.max(cm.decimalDigits(), 0) + ")";
            case java.sql.Types.DOUBLE -> "DOUBLE";
            case java.sql.Types.REAL, java.sql.Types.FLOAT -> "REAL";
            case java.sql.Types.TIMESTAMP -> "TIMESTAMP";
            case java.sql.Types.DATE -> "DATE";
            case java.sql.Types.TIME -> "TIME";
            case java.sql.Types.BOOLEAN -> "BIT";
            default -> cm.typeName() == null ? "VARCHAR(255)"
                    : cm.typeName().toUpperCase(java.util.Locale.ROOT);
        };
    }

    @Override
    public String detectCompatMode(Connection connection) {
        // SELECT SF_GET_PARA_VALUE(1,'COMPATIBLE_MODE') → 1=Oracle, 2=MySQL, 0=默认
        try (java.sql.Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT SF_GET_PARA_VALUE(1,'COMPATIBLE_MODE')")) {
            if (rs.next()) {
                int v = rs.getInt(1);
                return switch (v) {
                    case 1 -> "ORACLE";
                    case 2 -> "MYSQL";
                    case 3 -> "DB2";
                    case 4 -> "SQLSERVER";
                    default -> "DEFAULT";
                };
            }
        } catch (SQLException e) {
            return null;
        }
        return null;
    }

    @Override
    protected boolean detectPartitioned(Connection connection, String schema, String table) {
        // DM8 分区主表不存数据，子表名为 主表名_分区名
        String sql = "SELECT COUNT(*) FROM DBA_PART_TABLES WHERE OWNER = ? AND TABLE_NAME = ?";
        try (var ps = connection.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        } catch (SQLException e) {
            return false;
        }
    }

    @Override
    public List<TableMeta> listTables(Connection connection, String schema) {
        // DM8 的 DatabaseMetaData 在部分版本对 schema 支持不佳，改用数据字典
        try {
            List<TableMeta> result = new ArrayList<>();
            String sql = "SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER = ? ORDER BY TABLE_NAME";
            try (var ps = connection.prepareStatement(sql)) {
                ps.setString(1, schema);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String t = rs.getString(1);
                        try {
                            result.add(inspect(connection, schema, t));
                        } catch (DialectException ignored) {
                            // 跳过无权限的表
                        }
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            return super.listTables(connection, schema);
        }
    }
}
