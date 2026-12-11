package com.archiver.core.dialect;

import com.archiver.core.spi.TableMeta;
import com.archiver.core.spi.UpsertStyle;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MySQL 8.0 方言（OceanBase MySQL 模式复用）。
 *
 * <p>要处理的坑（均经 MySQL 8.0.40 真机验证）：
 * <ol>
 *   <li><b>1093 错误</b>：{@code INSERT ... SELECT} 的 SELECT 部分若引用目标表，
 *       MySQL 直接报错。因此本方言<b>不使用</b> Oracle 族的两步法，
 *       统一走单语句 {@code ON DUPLICATE KEY UPDATE}。</li>
 *   <li><b>{@code VALUES(col)} 已废弃</b>（8.0.20+）。{@code INSERT ... SELECT}
 *       形式无法直接用行别名，必须通过<strong>派生表别名</strong>引用新行值。</li>
 *   <li><b>派生表必须包含全部被引用列</b>：{@code ON DUPLICATE KEY UPDATE} 里
 *       只能引用派生表里真实存在的列。批次 ID / 归档时刻若写成外层的字面量
 *       {@code ?}，就必须在派生表内部产出，否则报
 *       {@code Unknown column 'dt.ARCHIVE_BATCH_ID'}。</li>
 *   <li><b>不能出现两个 WHERE</b>：{@code appendWhere()} 已经带出 WHERE，
 *       再拼 {@code WHERE NOT EXISTS} 会得到 {@code WHERE ... WHERE ...} 的语法错误。</li>
 *   <li><b>VARCHAR 必须带长度</b>：不带长度的 {@code VARCHAR} 在 utf8mb4 下
 *       会超出 InnoDB 行大小上限，建表直接失败。</li>
 *   <li><b>字符集必须随源表继承</b>：冷表若落在默认字符集不同的冷库中，
 *       中文会截断或乱码。</li>
 * </ol>
 */
public class MySqlDialect extends AbstractDialect {

    /** 派生表别名。 */
    protected static final String DT = "dt";

    /** 表级属性键：字符集。 */
    public static final String OPT_CHARSET = "charset";
    /** 表级属性键：排序规则。 */
    public static final String OPT_COLLATION = "collation";
    /** 表级属性键：行格式。 */
    public static final String OPT_ROW_FORMAT = "rowFormat";

    @Override
    public String name() { return "mysql"; }

    @Override
    public String displayName() { return "MySQL 8.0"; }

    @Override
    public String quoteChar() { return "`"; }

    @Override
    public UpsertStyle upsertStyle() { return UpsertStyle.ON_DUPLICATE_KEY; }

    @Override
    public String setDifferenceSyntax() { return "NOT EXISTS + <=>"; }

    @Override
    public boolean supportsSkipLocked() { return true; }

    @Override
    public boolean supportsLobInSetOp() { return false; }

    @Override
    public String schemaConcept() { return "DATABASE"; }

    // ── 时间参数绑定 ───────────────────────────────────────────────────────

    /**
     * 时间参数按<b>文本字面量</b>绑定，不走 {@code setTimestamp}。
     *
     * <p>原因：{@code setTimestamp} 会让驱动按「连接时区 ↔ JVM 时区」做换算，
     * 而 MySQL 的 {@code DATETIME} 列本身<b>不存时区</b>、存的就是墙上时间。
     * 驱动换算一次，水位线就会凭空偏移一个时差（东八区部署时正好差 8 小时），
     * 表现为「该归档的老数据没归档，不该归档的却搬走了」。
     *
     * <p>按 {@code 'yyyy-MM-dd HH:mm:ss'} 文本绑定时，MySQL 在比较时把字面量
     * 直接转成 DATETIME，全程不涉及时区，结果与写入端的墙上时间语义一致。
     */
    @Override
    public void setTimeParam(PreparedStatement ps, int index, java.time.LocalDateTime value)
            throws SQLException {
        if (value == null) {
            ps.setObject(index, null);
            return;
        }
        ps.setString(index, value.format(TIME_PATTERN));
    }

    /** MySQL 时间字面量格式。 */
    private static final java.time.format.DateTimeFormatter TIME_PATTERN =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 读取时间值：按 DATETIME 的墙上时间取，不经 {@code getTimestamp}。
     *
     * <p>{@code getTimestamp} 会把 DATETIME 按连接时区解释成瞬时点，
     * 再由 {@code toLocalDateTime()} 转回 JVM 时区 —— 与写入端同样多一次换算，
     * 会让「最旧归档时间」算错，进而把分片窗口划偏。
     */
    @Override
    public LocalDateTime readTime(ResultSet rs, int index) throws SQLException {
        try {
            LocalDateTime v = rs.getObject(index, LocalDateTime.class);
            if (v != null) return v;
        } catch (SQLException | RuntimeException ignored) {
            // 驱动不支持该取值方式时走兜底
        }
        String s = rs.getString(index);
        if (s == null || s.isBlank()) return null;
        try {
            return LocalDateTime.parse(s.trim().replace(' ', 'T'));
        } catch (RuntimeException e) {
            java.sql.Timestamp ts = rs.getTimestamp(index);
            return ts == null ? null : ts.toLocalDateTime();
        }
    }

    @Override
    public Map<String, String> extraColumnDefinitions() {
        // MySQL 的 TIMESTAMP 有 2038 上限、且默认带隐式时区换算，
        // 归档元数据列改用 DATETIME(3)：语义与源列一致，也更安全。
        Map<String, String> m = new LinkedHashMap<>();
        m.put(COL_BATCH_ID, "VARCHAR(40) NOT NULL");
        m.put(COL_ARCHIVED_AT, "DATETIME(3) NOT NULL");
        return m;
    }

    /** MySQL 的 database 对应 JDBC catalog。 */
    @Override
    protected String catalog(java.sql.Connection connection, String schema) {
        return schema;
    }

    /** MySQL 族用 catalog 承载 database，schemaPattern 恒为 null。 */
    @Override
    protected String schemaPattern(String schema) { return null; }

    @Override
    public String buildCreateSchemaSql(Connection connection, String schema) {
        return "CREATE DATABASE IF NOT EXISTS " + quoteIdentifier(schema);
    }

    @Override
    public TableMeta inspect(Connection connection, String schema, String table) {
        TableMeta meta = super.inspect(connection, schema, table);
        Map<String, String> options = fetchTableOptions(connection, schema, table);
        if (options.isEmpty()) return meta;
        return new TableMeta(meta.schema(), meta.table(), meta.columns(), meta.primaryKeys(),
                meta.indexes(), meta.partitioned(), options);
    }

    /**
     * 读取表级属性：字符集、排序规则、行格式。
     *
     * <p>冷表必须继承这些属性，否则中文在冷库里可能截断或乱码。
     */
    protected Map<String, String> fetchTableOptions(Connection connection, String schema, String table) {
        Map<String, String> opts = new LinkedHashMap<>();
        String sql = "SELECT t.TABLE_COLLATION, cs.CHARACTER_SET_NAME, t.ROW_FORMAT "
                + "FROM information_schema.TABLES t "
                + "LEFT JOIN information_schema.COLLATIONS cs ON cs.COLLATION_NAME = t.TABLE_COLLATION "
                + "WHERE t.TABLE_SCHEMA = ? AND t.TABLE_NAME = ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String collation = rs.getString("TABLE_COLLATION");
                    String charset = rs.getString("CHARACTER_SET_NAME");
                    String rowFormat = rs.getString("ROW_FORMAT");
                    if (charset != null && !charset.isBlank()) opts.put(OPT_CHARSET, charset);
                    if (collation != null && !collation.isBlank()) opts.put(OPT_COLLATION, collation);
                    if (rowFormat != null && !rowFormat.isBlank()) opts.put(OPT_ROW_FORMAT, rowFormat);
                }
            }
        } catch (SQLException e) {
            // 属性取不到不阻断建表：退化为数据库默认字符集
            return Map.of();
        }
        return opts;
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
            defs.add("  PRIMARY KEY (" + String.join(", ",
                    meta.primaryKeys().stream().map(this::quoteIdentifier).toList()) + ")");
        }
        sb.append(String.join(",\n", defs)).append("\n)")
                .append(" ENGINE=InnoDB");
        // 字符集与行格式随源表继承
        String charset = meta.option(OPT_CHARSET);
        String collation = meta.option(OPT_COLLATION);
        if (charset != null && !charset.isBlank()) {
            sb.append(" CHARACTER SET ").append(charset);
            if (collation != null && !collation.isBlank()) {
                sb.append(" COLLATE ").append(collation);
            }
        }
        String rowFormat = meta.option(OPT_ROW_FORMAT);
        if (rowFormat != null && !rowFormat.isBlank() && !"Dynamic".equalsIgnoreCase(rowFormat)) {
            sb.append(" ROW_FORMAT=").append(rowFormat);
        }
        return sb.toString();
    }

    @Override
    protected String columnDdlType(TableMeta.ColumnMeta cm) {
        return switch (cm.jdbcType()) {
            case java.sql.Types.CLOB, java.sql.Types.LONGVARCHAR, java.sql.Types.NCLOB -> "LONGTEXT";
            case java.sql.Types.BLOB, java.sql.Types.LONGVARBINARY -> "LONGBLOB";
            case java.sql.Types.TIMESTAMP, java.sql.Types.TIMESTAMP_WITH_TIMEZONE ->
                    "DATETIME(" + Math.max(cm.decimalDigits(), 0) + ")";
            case java.sql.Types.DATE -> "DATE";
            case java.sql.Types.TIME -> "TIME(" + Math.max(cm.decimalDigits(), 0) + ")";
            case java.sql.Types.BOOLEAN, java.sql.Types.BIT -> "TINYINT(1)";
            case java.sql.Types.DECIMAL, java.sql.Types.NUMERIC ->
                    "DECIMAL(" + Math.max(cm.size(), 1) + "," + Math.max(cm.decimalDigits(), 0) + ")";
            case java.sql.Types.DOUBLE -> "DOUBLE";
            case java.sql.Types.REAL, java.sql.Types.FLOAT -> "FLOAT";
            default -> {
                // 带长度的字符类型必须保留长度：
                // 不带长度的 VARCHAR 在 utf8mb4 下会超出 InnoDB 行大小上限，建表会失败
                String type = cm.typeName() == null ? "VARCHAR"
                        : cm.typeName().toUpperCase(java.util.Locale.ROOT);
                if (isSizedCharType(type) && cm.size() > 0) {
                    yield type + "(" + cm.size() + ")";
                }
                yield type;
            }
        };
    }

    /** 需要带长度限制的字符类型。 */
    private boolean isSizedCharType(String type) {
        return type.startsWith("VARCHAR") || type.startsWith("CHAR") || type.startsWith("VARBINARY");
    }

    @Override
    public List<SqlStatement> buildUpsertCopySql(TableMeta meta, String coldSchema, String coldTable,
                                              List<String> columnList, List<String> extraColumns,
                                              String hotWhere) {
        // 派生表包裹源查询：既规避 1093，又能用别名引用新行值。
        //
        // 关键：批次列必须在<b>派生表内部</b>产出（? AS ARCHIVE_BATCH_ID）。
        // 若把它们写成外层 SELECT 的字面量，ON DUPLICATE KEY UPDATE 里的
        // dt.ARCHIVE_BATCH_ID 就指向了一个不存在的列 → MySQL 1054。
        String inner = "SELECT " + hotColumnList(columnList);
        for (String extra : extraColumns) {
            inner += ", ? AS " + quoteIdentifier(extra);
        }
        inner += " FROM " + hotRef(meta) + appendWhere(hotWhere);

        StringBuilder sb = new StringBuilder();
        sb.append("INSERT INTO ").append(coldRef(coldSchema, coldTable))
                .append(" (").append(coldColumnList(columnList, extraColumns)).append(")\n")
                .append("SELECT ");
        // 外层 SELECT 的每一列都必须带 dt. 前缀：
        // 只给第一列加前缀会让其余列变成裸列名，一旦冷表与热表存在同名列
        // （本就是同名列）就会产生歧义引用。
        List<String> outerCols = new ArrayList<>();
        for (String col : columnList) {
            outerCols.add(DT + "." + quoteIdentifier(col));
        }
        for (String extra : extraColumns) {
            outerCols.add(DT + "." + quoteIdentifier(extra));
        }
        sb.append(String.join(", ", outerCols));
        sb.append("\nFROM (").append(inner).append(") AS ").append(DT).append("\n")
                .append("ON DUPLICATE KEY UPDATE ");
        List<String> sets = new ArrayList<>();
        for (String col : columnList) {
            if (isPk(meta, col)) continue;
            sets.add(quoteIdentifier(col) + " = " + DT + "." + quoteIdentifier(col));
        }
        for (String extra : extraColumns) {
            sets.add(quoteIdentifier(extra) + " = " + DT + "." + quoteIdentifier(extra));
        }
        if (sets.isEmpty()) {
            // 极端场景：只搬主键列。此时给一个无害的赋值，保证语法完整
            String fallback = !extraColumns.isEmpty() ? extraColumns.get(0) : columnList.get(0);
            sets.add(quoteIdentifier(fallback) + " = " + DT + "." + quoteIdentifier(fallback));
        }
        sb.append(String.join(",\n  ", sets));
        // 占位符顺序：派生表 SELECT 列表里的批次参数 → 派生表 WHERE 里的热侧参数
        return List.of(new SqlStatement(sb.toString(), ParamPlan.of(ParamGroup.BATCH, ParamGroup.WHERE)));
    }

    @Override
    public List<SqlStatement> buildVerifySetDiffSqls(TableMeta meta, String coldSchema, String coldTable,
                                                     List<String> columnList, String hotWhere, String coldWhere) {
        // MySQL 无 MINUS/EXCEPT，用 NOT EXISTS + <=>（空值安全比较）。
        //
        // <b>两侧各自包一层派生表</b>：热侧、冷侧的 WHERE 条件都放在各自派生表内部，
        // 于是条件里的未限定列名（Id、CreatedAt、ARCHIVE_BATCH_ID）只会解析到
        // 本层唯一的来源表，不会与外层同名列产生歧义。
        //
        // <b>参数计划必须与占位符严格对应</b>：
        // 第 1 条中热侧条件（hotWhere）在前、冷侧条件（coldWhere）在后；
        // 第 2 条反过来。早期版本第 1 条只写了 hotWhere 却声明了两组参数计划，
        // 真机表现为 “Parameter index out of range (4 > 3)” —— 校验根本执行不了，
        // 归档会在校验环节直接失败。
        String cols = hotColumnList(columnList);

        // 热侧派生表
        String hotSide = "SELECT " + cols + " FROM " + hotRef(meta) + appendWhere(hotWhere);
        // 冷侧派生表
        String coldSide = "SELECT " + cols + " FROM " + coldRef(coldSchema, coldTable)
                + appendWhere(coldWhere);

        // 第 1 条：热侧 − 冷侧（热表有、冷表没有的行）
        StringBuilder d1 = new StringBuilder();
        d1.append("SELECT COUNT(*) FROM (").append(hotSide).append(") h\n")
                .append("WHERE NOT EXISTS (SELECT 1 FROM (").append(coldSide).append(") c\n")
                .append("  WHERE ").append(joinOnPk(meta, "c", "h"));
        for (String col : columnList) {
            if (isPk(meta, col)) continue;
            d1.append(" AND c.").append(quoteIdentifier(col)).append(" <=> h.").append(quoteIdentifier(col));
        }
        d1.append(")");

        // 第 2 条：冷侧 − 热侧（冷表有、热表没有的行）
        StringBuilder d2 = new StringBuilder();
        d2.append("SELECT COUNT(*) FROM (").append(coldSide).append(") c\n")
                .append("WHERE NOT EXISTS (SELECT 1 FROM (").append(hotSide).append(") h\n")
                .append("  WHERE ").append(joinOnPk(meta, "h", "c"));
        for (String col : columnList) {
            if (isPk(meta, col)) continue;
            d2.append(" AND h.").append(quoteIdentifier(col)).append(" <=> c.").append(quoteIdentifier(col));
        }
        d2.append(")");

        // 占位符顺序：第 1 条 = 热侧 → 冷侧；第 2 条 = 冷侧 → 热侧
        return List.of(
                new SqlStatement(d1.toString(), ParamPlan.of(ParamGroup.WHERE, ParamGroup.COLD_WHERE)),
                new SqlStatement(d2.toString(), ParamPlan.of(ParamGroup.COLD_WHERE, ParamGroup.WHERE)));
    }

    protected String joinOnPk(TableMeta meta, String left, String right) {
        List<String> conds = new ArrayList<>();
        for (String pkc : meta.primaryKeys()) {
            conds.add(left + "." + quoteIdentifier(pkc) + " = " + right + "." + quoteIdentifier(pkc));
        }
        return conds.isEmpty() ? "1=1" : String.join(" AND ", conds);
    }
}
