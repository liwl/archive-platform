package com.archiver.core.dialect;

import com.archiver.core.spi.TableMeta;
import com.archiver.core.spi.UpsertStyle;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * PostgreSQL 方言（含 openGauss / 瀚高 HighGo 等 PG 兼容库）。
 *
 * <p>PG 是 5 家里实现最省心的：
 * <ul>
 *   <li>{@code ON CONFLICT (pk) DO UPDATE} 单语句完成 UPSERT，无 1093 类问题；</li>
 *   <li>{@code EXCEPT} 直接对应 Oracle 的 {@code MINUS}；</li>
 *   <li>冷 schema 是真正的 schema（{@code CREATE SCHEMA}）。</li>
 * </ul>
 */
public class PostgresDialect extends AbstractDialect {

    @Override
    public String name() { return "postgresql"; }

    @Override
    public String displayName() { return "PostgreSQL"; }

    @Override
    public String quoteChar() { return "\""; }

    @Override
    public UpsertStyle upsertStyle() { return UpsertStyle.ON_CONFLICT; }

    @Override
    public String setDifferenceSyntax() { return "EXCEPT"; }

    @Override
    public boolean supportsSkipLocked() { return true; }

    @Override
    public boolean supportsLobInSetOp() { return true; }

    @Override
    public String schemaConcept() { return "SCHEMA"; }

    @Override
    public String buildCreateSchemaSql(Connection connection, String schema) {
        return "CREATE SCHEMA IF NOT EXISTS " + quoteIdentifier(schema);
    }

    @Override
    protected boolean detectPartitioned(java.sql.Connection connection, String schema, String table) {
        String sql = "SELECT c.relkind FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE c.relname = ? AND n.nspname = ?";
        try (var ps = connection.prepareStatement(sql)) {
            ps.setString(1, table);
            ps.setString(2, schema);
            try (var rs = ps.executeQuery()) {
                return rs.next() && "p".equals(rs.getString(1));
            }
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public String buildCreateColdTableSql(TableMeta meta, String coldSchema, String coldTable,
                                          Map<String, String> extraColumns) {
        StringBuilder sb = new StringBuilder();
        sb.append("CREATE TABLE IF NOT EXISTS ").append(coldRef(coldSchema, coldTable)).append(" (\n");
        List<String> defs = new ArrayList<>();
        for (String col : meta.businessColumns()) {
            TableMeta.ColumnMeta cm = meta.column(col);
            defs.add("  " + quoteIdentifier(col) + " " + columnDdlType(cm)
                    + (cm.nullable() ? "" : " NOT NULL"));
        }
        for (Map.Entry<String, String> e : orderedExtraColumns(extraColumns)) {
            defs.add("  " + quoteIdentifier(e.getKey()) + " " + e.getValue());
        }
        if (!meta.primaryKeys().isEmpty()) {
            defs.add("  CONSTRAINT " + quoteIdentifier("PK_" + coldTable)
                    + " PRIMARY KEY (" + String.join(", ",
                    meta.primaryKeys().stream().map(this::quoteIdentifier).toList()) + ")");
        }
        sb.append(String.join(",\n", defs)).append("\n)");
        return sb.toString();
    }

    @Override
    protected String columnDdlType(TableMeta.ColumnMeta cm) {
        // 优先沿用源类型名并补回长度/精度：VARCHAR(40) 不能被写成无长度 VARCHAR
        // （在 PG 里那是 unlimited），TIMESTAMP(6) 也不能丢掉小数秒精度。
        String raw = cm.typeName();
        String name = (raw == null || raw.isBlank())
                ? fallbackDdlType(cm.jdbcType())
                : raw.trim().toUpperCase(java.util.Locale.ROOT);
        if (name.contains("(")) return name;

        int type = cm.jdbcType();
        if (isLob(type, name) || "TEXT".equals(name) || "BYTEA".equals(name)) return name;

        if (type == java.sql.Types.DECIMAL || type == java.sql.Types.NUMERIC) {
            int precision = cm.size() > 0 ? cm.size() : 38;
            return name + "(" + precision + "," + Math.max(cm.decimalDigits(), 0) + ")";
        }
        if (type == java.sql.Types.CHAR || type == java.sql.Types.VARCHAR
                || type == java.sql.Types.NCHAR || type == java.sql.Types.NVARCHAR) {
            int length = cm.size() > 0 ? cm.size() : 255;
            return name + "(" + length + ")";
        }
        if (type == java.sql.Types.TIMESTAMP || type == java.sql.Types.TIMESTAMP_WITH_TIMEZONE
                || type == java.sql.Types.TIME || type == java.sql.Types.TIME_WITH_TIMEZONE) {
            return name + "(" + Math.max(cm.decimalDigits(), 0) + ")";
        }
        return name;
    }

    /** TYPE_NAME 缺失时的兜底类型名。 */
    private String fallbackDdlType(int jdbcType) {
        return switch (jdbcType) {
            case java.sql.Types.CLOB, java.sql.Types.LONGVARCHAR, java.sql.Types.NCLOB -> "TEXT";
            case java.sql.Types.BLOB, java.sql.Types.LONGVARBINARY,
                 java.sql.Types.BINARY, java.sql.Types.VARBINARY -> "BYTEA";
            case java.sql.Types.DECIMAL, java.sql.Types.NUMERIC -> "NUMERIC";
            case java.sql.Types.DOUBLE -> "DOUBLE PRECISION";
            case java.sql.Types.REAL, java.sql.Types.FLOAT -> "REAL";
            case java.sql.Types.TIMESTAMP_WITH_TIMEZONE -> "TIMESTAMP WITH TIME ZONE";
            case java.sql.Types.TIMESTAMP -> "TIMESTAMP";
            case java.sql.Types.TIME_WITH_TIMEZONE -> "TIME WITH TIME ZONE";
            case java.sql.Types.TIME -> "TIME";
            case java.sql.Types.DATE -> "DATE";
            case java.sql.Types.BOOLEAN, java.sql.Types.BIT -> "BOOLEAN";
            case java.sql.Types.CHAR, java.sql.Types.NCHAR -> "CHAR";
            default -> "VARCHAR";
        };
    }

    @Override
    public List<SqlStatement> buildUpsertCopySql(TableMeta meta, String coldSchema, String coldTable,
                                              List<String> columnList, List<String> extraColumns,
                                              String hotWhere) {
        // 参数顺序：batchId, archivedAt（SELECT 列表），随后是热侧条件参数
        String sql = "INSERT INTO " + coldRef(coldSchema, coldTable)
                + " (" + coldColumnList(columnList, extraColumns) + ")\n"
                + "SELECT " + hotColumnList(columnList) + ", ?, ?\n"
                + "FROM " + hotRef(meta)
                + appendWhere(hotWhere);
        if (!meta.primaryKeys().isEmpty()) {
            sql += "\nON CONFLICT (" + String.join(", ",
                    meta.primaryKeys().stream().map(this::quoteIdentifier).toList()) + ") DO UPDATE SET ";
            List<String> sets = new ArrayList<>();
            for (String col : columnList) {
                if (isPk(meta, col)) continue;
                sets.add(quoteIdentifier(col) + " = EXCLUDED." + quoteIdentifier(col));
            }
            for (String extra : extraColumns) {
                sets.add(quoteIdentifier(extra) + " = EXCLUDED." + quoteIdentifier(extra));
            }
            sql += String.join(",\n  ", sets);
        }
        return List.of(new SqlStatement(sql, ParamPlan.of(ParamGroup.BATCH, ParamGroup.WHERE)));
    }

    @Override
    public List<SqlStatement> buildVerifySetDiffSqls(TableMeta meta, String coldSchema, String coldTable,
                                                     List<String> columnList, String hotWhere, String coldWhere) {
        String cols = hotColumnList(columnList);
        String hotSide = "SELECT " + cols + " FROM " + hotRef(meta) + appendWhere(hotWhere);
        String coldSide = "SELECT " + cols + " FROM " + coldRef(coldSchema, coldTable)
                + appendWhere(coldWhere);
        // 两个方向拆成两条语句：占位符各只出现一次，参数不会错位
        String d1 = "SELECT COUNT(*) FROM (" + hotSide + " EXCEPT " + coldSide + ") d";
        String d2 = "SELECT COUNT(*) FROM (" + coldSide + " EXCEPT " + hotSide + ") d";
        return List.of(
                new SqlStatement(d1, ParamPlan.of(ParamGroup.WHERE, ParamGroup.COLD_WHERE)),
                new SqlStatement(d2, ParamPlan.of(ParamGroup.COLD_WHERE, ParamGroup.WHERE)));
    }
}
