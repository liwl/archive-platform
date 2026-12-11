package com.archiver.core.dialect;

import com.archiver.core.spi.TableMeta;
import com.archiver.core.spi.UpsertStyle;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Oracle 族方言基类：达梦 DM8 / 金仓 KingbaseES(Oracle 模式) / OceanBase(Oracle 模式)。
 *
 * <p>Oracle 族共性：
 * <ul>
 *   <li>标识符用双引号；</li>
 *   <li>集合差用 {@code MINUS}；</li>
 *   <li>无 {@code SKIP LOCKED}。</li>
 * </ul>
 *
 * <p><b>UPSERT 策略可切换</b>：达梦 8.1 的 {@code MERGE INTO} 存在语义限制
 * （{@code ON} 子句不支持子查询、{@code UPDATE} 子句不能引用 {@code INSERT} 分支值、
 * {@code USING} 为复杂视图时优化器可能拒绝执行），因此默认使用<strong>两步法</strong>：
 * <pre>
 *   UPDATE cold SET ... WHERE pk IN (SELECT pk FROM hot WHERE ...)
 *   INSERT INTO cold SELECT ... FROM hot WHERE ... AND NOT EXISTS (SELECT 1 FROM cold ...)
 * </pre>
 * 两步在同一事务内执行，整体幂等。金仓与 OB 的 Oracle 模式可将 {@code useMerge} 置为 true。
 */
public class OracleFamilyDialect extends AbstractDialect {

    /** 是否使用 MERGE（false 则用两步法）。 */
    protected final boolean useMerge;

    protected OracleFamilyDialect(boolean useMerge) {
        this.useMerge = useMerge;
    }

    @Override
    public String quoteChar() { return "\""; }

    @Override
    public String displayName() { return "Oracle 兼容模式"; }

    @Override
    public String name() { return "oracle-family"; }

    @Override
    public UpsertStyle upsertStyle() {
        return useMerge ? UpsertStyle.MERGE : UpsertStyle.TWO_STEP;
    }

    @Override
    public String setDifferenceSyntax() { return "MINUS"; }

    @Override
    public boolean supportsSkipLocked() { return false; }

    @Override
    public boolean supportsLobInSetOp() { return false; }

    @Override
    public String schemaConcept() { return "SCHEMA"; }

    @Override
    protected String columnDdlType(TableMeta.ColumnMeta cm) {
        // 与达梦同理：冷表在同实例内拷贝，沿用 JDBC 元数据里的源类型名，
        // 并补回 size/decimalDigits，避免 VARCHAR(40) 退化成 VARCHAR、
        // TIMESTAMP(6) 退化成 TIMESTAMP。金仓/OceanBase Oracle 模式共用本实现。
        String raw = cm.typeName();
        String name = (raw == null || raw.isBlank())
                ? fallbackDdlType(cm.jdbcType())
                : raw.trim().toUpperCase(java.util.Locale.ROOT);
        if (name.contains("(")) return name;

        int type = cm.jdbcType();
        if (isLob(type, name)) return name;

        if (type == java.sql.Types.DECIMAL || type == java.sql.Types.NUMERIC) {
            int precision = cm.size() > 0 ? cm.size() : 38;
            return name + "(" + precision + "," + Math.max(cm.decimalDigits(), 0) + ")";
        }
        if (type == java.sql.Types.CHAR || type == java.sql.Types.VARCHAR
                || type == java.sql.Types.NCHAR || type == java.sql.Types.NVARCHAR
                || type == java.sql.Types.BINARY || type == java.sql.Types.VARBINARY) {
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
            case java.sql.Types.CLOB, java.sql.Types.LONGVARCHAR, java.sql.Types.NCLOB -> "CLOB";
            case java.sql.Types.BLOB, java.sql.Types.LONGVARBINARY -> "BLOB";
            case java.sql.Types.DECIMAL, java.sql.Types.NUMERIC -> "NUMBER";
            case java.sql.Types.TINYINT -> "TINYINT";
            case java.sql.Types.SMALLINT -> "SMALLINT";
            case java.sql.Types.INTEGER -> "INT";
            case java.sql.Types.BIGINT -> "BIGINT";
            case java.sql.Types.DOUBLE -> "DOUBLE";
            case java.sql.Types.REAL, java.sql.Types.FLOAT -> "FLOAT";
            case java.sql.Types.TIMESTAMP, java.sql.Types.TIMESTAMP_WITH_TIMEZONE -> "TIMESTAMP";
            case java.sql.Types.DATE -> "DATE";
            case java.sql.Types.TIME, java.sql.Types.TIME_WITH_TIMEZONE -> "TIME";
            case java.sql.Types.BOOLEAN, java.sql.Types.BIT -> "NUMBER(1)";
            case java.sql.Types.CHAR, java.sql.Types.NCHAR -> "CHAR";
            case java.sql.Types.BINARY -> "BINARY";
            case java.sql.Types.VARBINARY -> "VARBINARY";
            default -> "VARCHAR";
        };
    }

    @Override
    public String buildCreateColdTableSql(TableMeta meta, String coldSchema, String coldTable,
                                          Map<String, String> extraColumns) {
        StringBuilder sb = new StringBuilder();
        sb.append("CREATE TABLE ").append(coldRef(coldSchema, coldTable)).append(" (\n");
        List<String> defs = new ArrayList<>();
        for (String col : meta.businessColumns()) {
            TableMeta.ColumnMeta cm = meta.column(col);
            // 主键列必须在此处一次性声明为 NOT NULL：
            // 若在业务列之后再补一条 "<pk> NOT NULL"，会形成重复列定义 → ORA-00957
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

    @Override
    public List<SqlStatement> buildUpsertCopySql(TableMeta meta, String coldSchema, String coldTable,
                                              List<String> columnList, List<String> extraColumns,
                                              String hotWhere) {
        return useMerge
                ? List.of(buildMergeStatement(meta, coldSchema, coldTable, columnList, extraColumns, hotWhere))
                : buildTwoStepStatements(meta, coldSchema, coldTable, columnList, extraColumns, hotWhere);
    }

    /** MERGE 单语句版。 */
    protected SqlStatement buildMergeStatement(TableMeta meta, String coldSchema, String coldTable,
                                            List<String> columnList, List<String> extraColumns,
                                            String hotWhere) {
        // USING 子句中先绑定 BATCH 参数，再绑定 WHERE 参数 —— 与两步法保持一致的参数顺序
        StringBuilder sb = new StringBuilder();
        sb.append("MERGE INTO ").append(coldRef(coldSchema, coldTable)).append(" tgt\n")
                .append("USING (SELECT ").append(hotColumnList(columnList));
        for (String extra : extraColumns) {
            sb.append(", ? AS ").append(quoteIdentifier(extra));
        }
        sb.append(" FROM ").append(hotRef(meta)).append(appendWhere(hotWhere)).append(") src\n")
                .append("ON (");
        List<String> conds = new ArrayList<>();
        for (String pkc : meta.primaryKeys()) {
            conds.add("tgt." + quoteIdentifier(pkc) + " = src." + quoteIdentifier(pkc));
        }
        sb.append(conds.isEmpty() ? "1=1" : String.join(" AND ", conds)).append(")\n");

        List<String> updates = new ArrayList<>();
        for (String col : columnList) {
            if (isPk(meta, col)) continue;
            updates.add("tgt." + quoteIdentifier(col) + " = src." + quoteIdentifier(col));
        }
        for (String extra : extraColumns) {
            updates.add("tgt." + quoteIdentifier(extra) + " = src." + quoteIdentifier(extra));
        }
        sb.append("WHEN MATCHED THEN UPDATE SET ").append(String.join(", ", updates)).append("\n");

        List<String> insertCols = new ArrayList<>(columnList);
        insertCols.addAll(extraColumns);
        List<String> insertVals = new ArrayList<>();
        for (String col : insertCols) {
            insertVals.add("src." + quoteIdentifier(col));
        }
        sb.append("WHEN NOT MATCHED THEN INSERT (").append(coldColumnList(insertCols, List.of()))
                .append(") VALUES (").append(String.join(", ", insertVals)).append(")");
        return new SqlStatement(sb.toString(), ParamPlan.of(ParamGroup.BATCH, ParamGroup.WHERE));
    }

    /**
     * 两步法：先 UPDATE 已存在的冷行，再 INSERT 尚不存在的行。
     *
     * <p>两步在同一事务内执行。参数顺序：
     * <ol>
     *   <li>第一步：批次参数 + 热侧条件参数（BATCH → WHERE）；</li>
     *   <li>第二步：批次参数 + 热侧条件参数（BATCH → WHERE）。</li>
     * </ol>
     *
     * <p><b>每条语句里 hotWhere 只出现一次</b>：UPDATE 的 WHERE 用 hotWhere 圈定
     * 「哪些冷行需要刷新」，SET 子句则按主键关联热表取新值（主键唯一，关联到的是同一行）。
     * 若把 hotWhere 在同一语句里写两遍，占位符会翻倍、参数错位，
     * 表现为「校验恒为 0」这类假象，甚至直接抛参数越界。
     */
    protected List<SqlStatement> buildTwoStepStatements(TableMeta meta, String coldSchema, String coldTable,
                                                      List<String> columnList, List<String> extraColumns,
                                                      String hotWhere) {
        // 第一步：UPDATE 冷表中已存在的主键
        // SET 子句：业务列按主键关联热表取新值；归档元数据列用绑定参数写入
        List<String> setClauses = new ArrayList<>();
        for (String col : columnList) {
            if (isPk(meta, col)) continue;
            setClauses.add(quoteIdentifier(col) + " = (SELECT src." + quoteIdentifier(col)
                    + " FROM " + hotRef(meta) + " src WHERE " + joinPkEquals(meta, "src", "tgt") + ")");
        }
        for (String extra : extraColumns) {
            setClauses.add(quoteIdentifier(extra) + " = ?");
        }
        StringBuilder update = new StringBuilder();
        update.append("UPDATE ").append(coldRef(coldSchema, coldTable)).append(" tgt\n")
                .append("SET ").append(String.join(",\n    ", setClauses)).append("\n")
                .append("WHERE ").append(pkJoin(meta, "tgt")).append(" IN (SELECT src.")
                .append(pkSelectList(meta)).append(" FROM ").append(hotRef(meta))
                .append(" src").append(appendWhere(hotWhere)).append(")");

        // 第二步：INSERT 尚不存在的主键
        StringBuilder insert = new StringBuilder();
        insert.append("INSERT INTO ").append(coldRef(coldSchema, coldTable))
                .append(" (").append(coldColumnList(columnList, extraColumns)).append(")\n")
                .append("SELECT ").append(hotColumnList(columnList)).append(", ?, ?\n")
                .append("FROM ").append(hotRef(meta)).append(" src").append(appendWhere(hotWhere))
                .append("\nAND NOT EXISTS (SELECT 1 FROM ").append(coldRef(coldSchema, coldTable))
                .append(" tgt WHERE ").append(joinPkEquals(meta, "tgt", "src")).append(")");

        // 第一步的占位符顺序：SET 子句里的批次参数 → WHERE 里的热侧参数
        return List.of(
                new SqlStatement(update.toString(), ParamPlan.of(ParamGroup.BATCH, ParamGroup.WHERE)),
                new SqlStatement(insert.toString(), ParamPlan.of(ParamGroup.BATCH, ParamGroup.WHERE)));
    }

    /** 生成 src.<pk> = tgt.<pk> 形式的主键关联条件。 */
    private String joinPkEquals(TableMeta meta, String src, String tgt) {
        List<String> conds = new ArrayList<>();
        for (String pkc : meta.primaryKeys()) {
            conds.add(src + "." + quoteIdentifier(pkc) + " = " + tgt + "." + quoteIdentifier(pkc));
        }
        return conds.isEmpty() ? "1=1" : String.join(" AND ", conds);
    }

    /** 生成 tgt.<pk> 形式的主键列表（用于 IN 子句左值）。 */
    private String pkJoin(TableMeta meta, String tgt) {
        List<String> cols = new ArrayList<>();
        for (String pkc : meta.primaryKeys()) {
            cols.add(tgt + "." + quoteIdentifier(pkc));
        }
        return cols.isEmpty() ? "1=1" : String.join(", ", cols);
    }

    /** 生成子查询要选取的主键列表。 */
    private String pkSelectList(TableMeta meta) {
        List<String> cols = new ArrayList<>();
        for (String pkc : meta.primaryKeys()) {
            cols.add(quoteIdentifier(pkc));
        }
        return cols.isEmpty() ? "1" : String.join(", ", cols);
    }

    @Override
    public List<SqlStatement> buildVerifySetDiffSqls(TableMeta meta, String coldSchema, String coldTable,
                                                     List<String> columnList, String hotWhere, String coldWhere) {
        // DM8 默认禁止大字段比较：MINUS 投影里只要含 CLOB/TEXT 列就会报
        // 「无法比较的数据类型」(-6116)。不支持集合运算 LOB 的方言只比较可比列，
        // 主键列始终保留，行级差集语义不变（仅不校验大字段内容）。
        List<String> comparableColumns = columnList;
        if (!supportsLobInSetOp()) {
            comparableColumns = columnList.stream()
                    .filter(col -> {
                        TableMeta.ColumnMeta cm = meta.column(col);
                        return cm == null || !cm.lob();
                    })
                    .toList();
            if (comparableColumns.isEmpty() && !meta.primaryKeys().isEmpty()) {
                comparableColumns = meta.primaryKeys();
            }
        }
        String cols = hotColumnList(comparableColumns);
        String hotSide = "SELECT " + cols + " FROM " + hotRef(meta) + appendWhere(hotWhere);
        String coldSide = "SELECT " + cols + " FROM " + coldRef(coldSchema, coldTable)
                + appendWhere(coldWhere);
        // 两个方向拆成两条语句：占位符各只出现一次，参数不会错位
        String d1 = "SELECT COUNT(*) FROM (" + hotSide + " MINUS " + coldSide + ") d";
        String d2 = "SELECT COUNT(*) FROM (" + coldSide + " MINUS " + hotSide + ") d";
        return List.of(
                new SqlStatement(d1, ParamPlan.of(ParamGroup.WHERE, ParamGroup.COLD_WHERE)),
                new SqlStatement(d2, ParamPlan.of(ParamGroup.COLD_WHERE, ParamGroup.WHERE)));
    }
}
