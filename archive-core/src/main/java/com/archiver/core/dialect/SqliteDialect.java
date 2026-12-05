package com.archiver.core.dialect;

import com.archiver.core.spi.TableMeta;
import com.archiver.core.spi.UpsertStyle;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SQLite 方言。
 *
 * <p>用途有二：
 * <ol>
 *   <li><b>试运行环境</b>：让使用者在没有国产库的环境下也能完整验证归档流程；</li>
 *   <li><b>端到端测试</b>：作为真实的 JDBC 目标库跑通 copy → verify → delete 全链路。</li>
 * </ol>
 *
 * <p><b>关键陷阱</b>：SQLite 的 {@code INSERT ... SELECT ... ON CONFLICT} 存在解析歧义 ——
 * 解析器无法判断 {@code ON} 是 UPSERT 的开头还是 JOIN 的 ON 子句。
 * SQLite 官方要求 SELECT 必须带 WHERE 子句（哪怕只是 {@code WHERE true}）来消歧。
 * 本方言因此保证所有 UPSERT 语句的 SELECT 部分都带 WHERE。
 */
public class SqliteDialect extends AbstractDialect {

    @Override
    public String name() { return "sqlite"; }

    @Override
    public String displayName() { return "SQLite 3"; }

    @Override
    public String quoteChar() { return "\""; }

    @Override
    public UpsertStyle upsertStyle() { return UpsertStyle.ON_CONFLICT; }

    @Override
    public String setDifferenceSyntax() { return "EXCEPT"; }

    @Override
    public boolean supportsSkipLocked() { return false; }

    @Override
    public boolean supportsLobInSetOp() { return true; }

    @Override
    public String schemaConcept() { return "ATTACH DATABASE"; }

    /**
     * 时间参数绑定：按 ISO-8601 文本绑定。
     *
     * <p>SQLite 没有原生时间类型，{@code setTimestamp} 会被驱动落成整数毫秒。
     * 而源表的时间列通常以文本存储，SQLite 比较规则中「TEXT 恒大于 INTEGER」，
     * 于是 {@code created_at < ?} 恒为假。因此这里统一按
     * {@code LocalDateTime.toString()} 的 ISO-8601 形态（{@code yyyy-MM-dd'T'HH:mm:ss[.fff...]})
     * 绑定 —— 该形态与 {@code LocalDateTime.toString()} 写出的数据逐字符一致，
     * 字典序比较即时间序比较。
     *
     * <p><b>约定</b>：使用 SQLite 方言时，源表的时间列应存为上述 ISO-8601 文本。
     */
    @Override
    public void setTimeParam(java.sql.PreparedStatement ps, int index,
                             java.time.LocalDateTime value) throws SQLException {
        ps.setString(index, formatTime(value));
    }

    /** ISO-8601 文本形态（与 {@code LocalDateTime.toString()} 一致）。 */
    public static String formatTime(java.time.LocalDateTime value) {
        return value == null ? null : value.toString();
    }

    /**
     * 读取时间值：按 ISO-8601 文本解析。
     *
     * <p>SQLite 的 TEXT 列用 {@code getTimestamp} 读取并不可靠（驱动按声明类型推断转换），
     * 因此这里直接取文本再解析。
     */
    @Override
    public java.time.LocalDateTime readTime(ResultSet rs, int index) throws SQLException {
        String s = rs.getString(index);
        if (s == null || s.isBlank()) return null;
        try {
            return java.time.LocalDateTime.parse(s.trim());
        } catch (java.time.format.DateTimeParseException e) {
            // 兜底：交给驱动按默认格式解析
            java.sql.Timestamp ts = rs.getTimestamp(index);
            return ts == null ? null : ts.toLocalDateTime();
        }
    }

    @Override
    public Map<String, String> extraColumnDefinitions() {
        // SQLite 的 TEXT 亲和性；用 TIMESTAMP 会被判定为 NUMERIC 亲和性而尝试转数
        Map<String, String> m = new java.util.LinkedHashMap<>();
        m.put(COL_BATCH_ID, "TEXT NOT NULL");
        m.put(COL_ARCHIVED_AT, "TEXT NOT NULL");
        return m;
    }

    /**
     * 创建冷 schema：把冷库作为<b>独立物理文件</b>挂载。
     *
     * <p><b>为什么必须是真实文件</b>：SQLite 没有真正的 schema，冷端靠 ATTACH 实现。
     * 若挂载空库名（{@code ATTACH DATABASE ''}），冷表只存在于该连接的临时空间中，
     * 连接一关闭归档数据即全部消失 —— 属于数据丢失，绝不可用。
     * 这里按「热库同目录 + {@code .cold.db}」推导冷库文件，冷端数据可长期留存。
     */
    @Override
    public String buildCreateSchemaSql(Connection connection, String schema) {
        String path = coldDatabasePath(connection);
        return "ATTACH DATABASE '" + path.replace("'", "''") + "' AS " + quoteIdentifier(schema);
    }

    /** 冷库文件路径：热库所在目录下的 {@code <热库名>.cold.db}。 */
    protected String coldDatabasePath(Connection connection) {
        String url = null;
        try {
            url = connection.getMetaData().getURL();
        } catch (SQLException ignored) {
            // 取不到 URL 时退化为当前目录
        }
        java.nio.file.Path base = null;
        if (url != null && url.startsWith("jdbc:sqlite:")) {
            String raw = url.substring("jdbc:sqlite:".length());
            if (!raw.isBlank() && !":memory:".equals(raw)) {
                base = java.nio.file.Paths.get(raw).toAbsolutePath();
            }
        }
        if (base == null) {
            base = java.nio.file.Paths.get(".").toAbsolutePath();
        }
        String fileName = base.getFileName().toString();
        int dot = fileName.lastIndexOf('.');
        if (dot > 0) fileName = fileName.substring(0, dot);
        return base.resolveSibling(fileName + ".cold.db").toString();
    }

    @Override
    protected String catalog(Connection connection, String schema) {
        return null;
    }

    @Override
    protected String schemaPattern(String schema) {
        return null;
    }

    /**
     * SQLite 的限定名。
     *
     * <p>{@code main} 是 SQLite 内置的主库名，不能作为附库名使用，
     * 因此主库表不加前缀；其余 schema（ATTACH 挂载的冷库）需加前缀限定。
     */
    @Override
    public String qualify(String schema, String table) {
        if (schema == null || schema.isBlank() || "main".equalsIgnoreCase(schema)
                || "temp".equalsIgnoreCase(schema)) {
            return quoteIdentifier(table);
        }
        return quoteIdentifier(schema) + "." + quoteIdentifier(table);
    }

    @Override
    protected String columnDdlType(TableMeta.ColumnMeta cm) {
        return switch (cm.jdbcType()) {
            case java.sql.Types.CLOB, java.sql.Types.LONGVARCHAR, java.sql.Types.NCLOB -> "TEXT";
            case java.sql.Types.BLOB, java.sql.Types.LONGVARBINARY -> "BLOB";
            case java.sql.Types.DECIMAL, java.sql.Types.NUMERIC ->
                    "DECIMAL(" + Math.max(cm.size(), 1) + "," + Math.max(cm.decimalDigits(), 0) + ")";
            case java.sql.Types.TIMESTAMP, java.sql.Types.TIMESTAMP_WITH_TIMEZONE -> "TEXT";
            case java.sql.Types.BOOLEAN, java.sql.Types.BIT -> "INTEGER";
            case java.sql.Types.DOUBLE -> "REAL";
            default -> cm.typeName() == null ? "TEXT" : cm.typeName().toUpperCase(java.util.Locale.ROOT);
        };
    }

    @Override
    public String buildCreateColdTableSql(TableMeta meta, String coldSchema, String coldTable,
                                          Map<String, String> extraColumns) {
        StringBuilder sb = new StringBuilder();
        sb.append("CREATE TABLE IF NOT EXISTS ").append(coldRef(coldSchema, coldTable)).append(" (\n");
        List<String> defs = new ArrayList<>();
        for (String col : meta.businessColumns()) {
            TableMeta.ColumnMeta cm = meta.column(col);
            defs.add("  " + quoteIdentifier(col) + " " + columnDdlType(cm));
        }
        for (Map.Entry<String, String> e : orderedExtraColumns(extraColumns)) {
            defs.add("  " + quoteIdentifier(e.getKey()) + " " + e.getValue());
        }
        if (!meta.primaryKeys().isEmpty()) {
            defs.add("  PRIMARY KEY (" + String.join(", ",
                    meta.primaryKeys().stream().map(this::quoteIdentifier).toList()) + ")");
        }
        sb.append(String.join(",\n", defs)).append("\n)");
        return sb.toString();
    }

    @Override
    public List<SqlStatement> buildUpsertCopySql(TableMeta meta, String coldSchema, String coldTable,
                                              List<String> columnList, List<String> extraColumns,
                                              String hotWhere) {
        // SQLite 解析歧义要求 SELECT 必须带 WHERE；hotWhere 恒非空，故此处安全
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
                sets.add(quoteIdentifier(col) + " = excluded." + quoteIdentifier(col));
            }
            for (String extra : extraColumns) {
                sets.add(quoteIdentifier(extra) + " = excluded." + quoteIdentifier(extra));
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

    // ── SQLite 元数据（PRAGMA 优先，DatabaseMetaData 兜底） ───────────────

    @Override
    public TableMeta inspect(Connection connection, String schema, String table) {
        try {
            List<TableMeta.ColumnMeta> columns = new ArrayList<>();
            List<String> pk = new ArrayList<>();

            // PRAGMA table_info(t) —— 表名不加引号限定
            String pragma = (schema == null || schema.isBlank() || "main".equalsIgnoreCase(schema))
                    ? "PRAGMA table_info(" + table + ")"
                    : "PRAGMA " + quoteIdentifier(schema) + ".table_info(" + table + ")";
            try (java.sql.Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery(pragma)) {
                while (rs.next()) {
                    String name = rs.getString("name");
                    String typeName = rs.getString("type");
                    int pkOrder = rs.getInt("pk");
                    int notNull = rs.getInt("notnull");
                    columns.add(new TableMeta.ColumnMeta(name, jdbcTypeOf(typeName), typeName,
                            0, 0, notNull == 0, isLobType(typeName)));
                    if (pkOrder > 0) {
                        pk.add(name);
                    }
                }
            }
            if (columns.isEmpty()) {
                throw new DialectException("表不存在或无访问权限: " + schema + "." + table);
            }
            // 主键按 pk 序号排序
            List<String> sortedPk = new ArrayList<>();
            for (int i = 1; i <= pk.size(); i++) {
                for (String p : pk) {
                    if (sortedPk.size() == i - 1) {
                        sortedPk.add(p);
                        break;
                    }
                }
            }
            pk = sortedPk;

            List<TableMeta.IndexMeta> indexes = new ArrayList<>();
            if (!pk.isEmpty()) {
                indexes.add(new TableMeta.IndexMeta("PK_" + table, pk, true, true));
            }
            // 必须读取普通索引：归档时间列上有没有索引，决定了能否按时间列分片
            // （有索引 → TIME 模式，无索引 → PK_RANGE 模式）。
            // 早期实现只报告主键索引，导致 SQLite 环境下 TIME 模式永远不会被选中，
            // 于是「按时间窗分片」这条路径完全没有端到端测试覆盖。
            indexes.addAll(readIndexes(connection, table));
            return new TableMeta(schema, table, columns, pk, indexes, false);
        } catch (SQLException e) {
            throw new DialectException("探测表元数据失败: " + schema + "." + table, e);
        }
    }

    /** 读取普通索引（PRAGMA index_list + index_info）。 */
    private List<TableMeta.IndexMeta> readIndexes(Connection connection, String table) {
        List<TableMeta.IndexMeta> result = new ArrayList<>();
        List<String> names = new ArrayList<>();
        try (java.sql.Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA index_list(" + table + ")")) {
            while (rs.next()) {
                String name = rs.getString("name");
                // sqlite_autoindex_* 是 UNIQUE/PRIMARY KEY 约束自动建的，已由主键索引覆盖
                if (name != null && !name.startsWith("sqlite_autoindex_")) {
                    names.add(name);
                }
            }
        } catch (SQLException e) {
            return result;   // 索引探测失败不影响归档主流程
        }
        for (String name : names) {
            List<String> cols = new ArrayList<>();
            try (java.sql.Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery("PRAGMA index_info(" + name + ")")) {
                while (rs.next()) {
                    String col = rs.getString("name");
                    if (col != null) cols.add(col);
                }
            } catch (SQLException ignored) {
                continue;
            }
            if (!cols.isEmpty()) {
                result.add(new TableMeta.IndexMeta(name, cols, false, true));
            }
        }
        return result;
    }

    /** SQLite 类型名 → JDBC 类型。 */
    private static int jdbcTypeOf(String typeName) {
        if (typeName == null) return java.sql.Types.VARCHAR;
        String t = typeName.toUpperCase(java.util.Locale.ROOT);
        if (t.contains("INT")) return java.sql.Types.BIGINT;
        if (t.contains("REAL") || t.contains("FLOA") || t.contains("DOUB")) return java.sql.Types.DOUBLE;
        if (t.contains("DEC") || t.contains("NUMERIC")) return java.sql.Types.DECIMAL;
        if (t.contains("BLOB")) return java.sql.Types.BLOB;
        if (t.contains("TEXT") || t.contains("CLOB")) return java.sql.Types.CLOB;
        if (t.contains("DATETIME") || t.contains("TIMESTAMP")) return java.sql.Types.TIMESTAMP;
        if (t.contains("DATE")) return java.sql.Types.DATE;
        return java.sql.Types.VARCHAR;
    }

    private static boolean isLobType(String typeName) {
        if (typeName == null) return false;
        String t = typeName.toUpperCase(java.util.Locale.ROOT);
        return t.contains("BLOB") || t.contains("TEXT") || t.contains("CLOB");
    }

    @Override
    public List<TableMeta> listTables(Connection connection, String schema) {
        List<TableMeta> result = new ArrayList<>();
        try {
            String master = (schema == null || schema.isBlank() || "main".equalsIgnoreCase(schema))
                    ? "sqlite_master"
                    : quoteIdentifier(schema) + ".sqlite_master";
            try (java.sql.Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT name FROM " + master
                                 + " WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name")) {
                List<String> names = new ArrayList<>();
                while (rs.next()) names.add(rs.getString(1));
                for (String n : names) {
                    try {
                        result.add(inspect(connection, schema, n));
                    } catch (DialectException ignored) {
                        // 跳过无法探测的表
                    }
                }
            }
        } catch (SQLException e) {
            throw new DialectException("列举表失败: " + schema, e);
        }
        return result;
    }
}
