package com.archiver.core.dialect;

import com.archiver.core.spi.DbDialect;
import com.archiver.core.spi.TableMeta;
import com.archiver.core.spi.UpsertStyle;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 方言基类：承载基于 JDBC {@link DatabaseMetaData} 的通用元数据探测与 SQL 拼装共性。
 *
 * <p>各家差异集中在 {@link #buildUpsertCopySql} 与 {@link #buildVerifySetDiffSql}，
 * 由子类覆写。
 */
public abstract class AbstractDialect implements DbDialect {

    /** 归档元数据列名。 */
    public static final String COL_BATCH_ID = DbDialect.COL_BATCH_ID;

    /** 归档元数据列名。 */
    public static final String COL_ARCHIVED_AT = DbDialect.COL_ARCHIVED_AT;

    /** 默认归档元数据列定义（插入有序）。 */
    public static Map<String, String> defaultExtraColumns() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put(COL_BATCH_ID, "VARCHAR(40) NOT NULL");
        m.put(COL_ARCHIVED_AT, "TIMESTAMP NOT NULL");
        return m;
    }

    /** 默认归档元数据列名列表（顺序固定）。 */
    public static List<String> defaultExtraColumnNames() {
        return List.of(COL_BATCH_ID, COL_ARCHIVED_AT);
    }

    // ── 元数据 ─────────────────────────────────────────────────────────────

    @Override
    public TableMeta inspect(Connection connection, String schema, String table) {
        try {
            DatabaseMetaData md = connection.getMetaData();
            List<TableMeta.ColumnMeta> columns = new ArrayList<>();
            List<String> pk = new ArrayList<>();
            Map<String, List<String>> indexColumns = new LinkedHashMap<>();
            Set<String> uniqueIndexes = new LinkedHashSet<>();

            try (ResultSet rs = md.getColumns(catalog(connection, schema), schemaPattern(schema), table, "%")) {
                while (rs.next()) {
                    String name = rs.getString("COLUMN_NAME");
                    int type = rs.getInt("DATA_TYPE");
                    String typeName = rs.getString("TYPE_NAME");
                    int size = safeInt(rs, "COLUMN_SIZE");
                    int digits = safeInt(rs, "DECIMAL_DIGITS");
                    boolean nullable = "YES".equalsIgnoreCase(rs.getString("IS_NULLABLE"));
                    columns.add(new TableMeta.ColumnMeta(name, type, typeName, size, digits,
                            nullable, isLob(type, typeName)));
                }
            }
            if (columns.isEmpty()) {
                throw new DialectException("表不存在或无访问权限: " + schema + "." + table);
            }

            try (ResultSet rs = md.getPrimaryKeys(catalog(connection, schema), schemaPattern(schema), table)) {
                while (rs.next()) {
                    pk.add(rs.getString("COLUMN_NAME"));
                }
            }

            try (ResultSet rs = md.getIndexInfo(catalog(connection, schema), schemaPattern(schema), table, false, true)) {
                while (rs.next()) {
                    String indexName = rs.getString("INDEX_NAME");
                    String columnName = rs.getString("COLUMN_NAME");
                    if (indexName == null || columnName == null) continue;
                    if ("PRIMARY".equalsIgnoreCase(indexName)) continue;
                    indexColumns.computeIfAbsent(indexName, k -> new ArrayList<>()).add(columnName);
                    if (!rs.getBoolean("NON_UNIQUE")) uniqueIndexes.add(indexName);
                }
            }

            List<TableMeta.IndexMeta> indexes = new ArrayList<>();
            for (Map.Entry<String, List<String>> e : indexColumns.entrySet()) {
                indexes.add(new TableMeta.IndexMeta(e.getKey(), e.getValue(),
                        uniqueIndexes.contains(e.getKey()), false));
            }
            if (!pk.isEmpty()) {
                indexes.add(new TableMeta.IndexMeta("PK_" + table, pk, true, true));
            }

            boolean partitioned = detectPartitioned(connection, schema, table);
            return new TableMeta(schema, table, columns, pk, indexes, partitioned);
        } catch (SQLException e) {
            throw new DialectException("探测表元数据失败: " + schema + "." + table, e);
        }
    }

    @Override
    public List<TableMeta> listTables(Connection connection, String schema) {
        List<TableMeta> result = new ArrayList<>();
        try {
            DatabaseMetaData md = connection.getMetaData();
            List<String> names = new ArrayList<>();
            try (ResultSet rs = md.getTables(catalog(connection, schema), schemaPattern(schema), "%",
                    new String[]{"TABLE"})) {
                while (rs.next()) {
                    names.add(rs.getString("TABLE_NAME"));
                }
            }
            for (String name : names) {
                try {
                    result.add(inspect(connection, schema, name));
                } catch (DialectException ignored) {
                    // 单表探测失败不影响整体列举
                }
            }
        } catch (SQLException e) {
            throw new DialectException("列举表失败: " + schema, e);
        }
        return result;
    }

    /** 判定是否为分区表。默认 false，由支持的方言覆写。 */
    protected boolean detectPartitioned(Connection connection, String schema, String table) {
        return false;
    }

    /** JDBC catalog。对 MySQL 族而言 database 即 catalog。 */
    protected String catalog(Connection connection, String schema) {
        try {
            return connection.getCatalog();
        } catch (SQLException e) {
            return null;
        }
    }

    /** JDBC schema 匹配模式。MySQL 族用 catalog 承载 schema，此处返回 null。 */
    protected String schemaPattern(String schema) {
        return schema;
    }

    protected int safeInt(ResultSet rs, String column) {
        try {
            int v = rs.getInt(column);
            return rs.wasNull() ? 0 : v;
        } catch (SQLException e) {
            return 0;
        }
    }

    protected boolean isLob(int jdbcType, String typeName) {
        return switch (jdbcType) {
            case java.sql.Types.CLOB, java.sql.Types.NCLOB, java.sql.Types.BLOB,
                 java.sql.Types.LONGVARBINARY, java.sql.Types.LONGVARCHAR -> true;
            default -> false;
        };
    }

    protected boolean isPk(TableMeta meta, String col) {
        return meta.primaryKeys().stream().anyMatch(p -> p.equalsIgnoreCase(col));
    }

    // ── SQL 拼装共性 ───────────────────────────────────────────────────────

    protected String hotRef(TableMeta meta) {
        return qualify(meta.schema(), meta.table());
    }

    protected String coldRef(String coldSchema, String coldTable) {
        return qualify(coldSchema, coldTable);
    }

    protected String coldColumnList(List<String> columnList, List<String> extraColumns) {
        List<String> all = new ArrayList<>(columnList);
        all.addAll(extraColumns);
        return String.join(", ", all.stream().map(this::quoteIdentifier).toList());
    }

    protected String hotColumnList(List<String> columnList) {
        return String.join(", ", columnList.stream().map(this::quoteIdentifier).toList());
    }

    protected String appendWhere(String whereClause) {
        return (whereClause == null || whereClause.isBlank()) ? "" : " WHERE " + whereClause;
    }

    // ── DDL ────────────────────────────────────────────────────────────────

    @Override
    public String buildCreateSchemaSql(Connection connection, String schema) {
        return "CREATE SCHEMA " + quoteIdentifier(schema);
    }

    /**
     * 归档元数据列的<b>确定性顺序</b>。
     *
     * <p>冷表列顺序必须稳定：{@code Map.of(...)} 的迭代顺序在 JVM 内随机，
     * 直接遍历会让冷表列顺序每次运行都可能不同，按位置读写即整体错位。
     * 这里固定为 批次 ID → 归档时刻 → 其余按名称排序。
     */
    protected List<Map.Entry<String, String>> orderedExtraColumns(Map<String, String> extras) {
        List<Map.Entry<String, String>> entries = new ArrayList<>(extras.entrySet());
        entries.sort((a, b) -> {
            int ra = extraColumnRank(a.getKey());
            int rb = extraColumnRank(b.getKey());
            if (ra != rb) return Integer.compare(ra, rb);
            return a.getKey().compareTo(b.getKey());
        });
        return entries;
    }

    private int extraColumnRank(String column) {
        if (COL_BATCH_ID.equalsIgnoreCase(column)) return 0;
        if (COL_ARCHIVED_AT.equalsIgnoreCase(column)) return 1;
        return 2;
    }

    @Override
    public String buildCreateColdTableSql(TableMeta meta, String coldSchema, String coldTable,
                                          Map<String, String> extraColumns) {
        StringBuilder sb = new StringBuilder();
        sb.append("CREATE TABLE ").append(coldRef(coldSchema, coldTable)).append(" (\n");
        List<String> defs = new ArrayList<>();
        for (String col : meta.businessColumns()) {
            TableMeta.ColumnMeta cm = meta.column(col);
            // 主键列在此一次性声明 NOT NULL；
            // 若业务列之后再补一条 "<pk> NOT NULL"，会形成重复列定义（ORA-00957）
            defs.add("  " + quoteIdentifier(col) + " " + columnDdlType(cm)
                    + (cm.nullable() && !isPk(meta, col) ? "" : " NOT NULL"));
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

    protected String columnDdlType(TableMeta.ColumnMeta cm) {
        return cm.typeName() == null ? "VARCHAR(255)" : cm.typeName().toUpperCase(Locale.ROOT);
    }

    @Override
    public String buildCreateIndexSql(String schema, String table, String indexName,
                                      List<String> columns, boolean unique) {
        return "CREATE " + (unique ? "UNIQUE " : "") + "INDEX " + quoteIdentifier(indexName)
                + " ON " + qualify(schema, table)
                + " (" + String.join(", ", columns.stream().map(this::quoteIdentifier).toList()) + ")";
    }

    @Override
    public String buildCountSql(String schema, String table, String where) {
        return "SELECT COUNT(*) FROM " + qualify(schema, table) + appendWhere(where);
    }

    @Override
    public String buildDeleteSql(TableMeta meta, String hotWhere) {
        return "DELETE FROM " + hotRef(meta) + appendWhere(hotWhere);
    }

    @Override
    public String buildSelectByPkSql(TableMeta meta, String coldSchema, String coldTable,
                                     List<String> columnList) {
        List<String> conds = new ArrayList<>();
        for (String pkc : meta.primaryKeys()) {
            conds.add(quoteIdentifier(pkc) + " = ?");
        }
        return "SELECT " + coldColumnList(columnList, List.of()) + " FROM "
                + coldRef(coldSchema, coldTable) + " WHERE " + String.join(" AND ", conds);
    }

    @Override
    public String buildSampleRowsSql(TableMeta meta, List<String> columnList,
                                     String hotWhere, int limit) {
        return "SELECT " + hotColumnList(columnList) + " FROM " + hotRef(meta)
                + appendWhere(hotWhere) + " LIMIT " + Math.max(1, limit);
    }

    @Override
    public boolean supportsSkipLocked() { return false; }

    @Override
    public UpsertStyle upsertStyle() { return UpsertStyle.PLAIN_INSERT; }

    @Override
    public String setDifferenceSyntax() { return "—"; }

    @Override
    public String schemaConcept() { return "SCHEMA"; }
}
