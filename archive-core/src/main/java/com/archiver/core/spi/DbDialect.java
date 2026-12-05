package com.archiver.core.spi;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 数据库方言 SPI。
 *
 * <p>设计原则：每种方言用其原生最优语法实现同等语义，不为统一而统一。
 * 抽象层只暴露"语义"，不暴露"语法"。
 *
 * <h3>参数绑定契约</h3>
 * SQL 中的 {@code ?} 占位符按参数组（{@link ParamGroup}）顺序绑定。
 * 引擎负责构造各组的具体参数值：
 * <ul>
 *   <li>{@link ParamGroup#BATCH} —— 归档批次 ID（String）；</li>
 *   <li>{@link ParamGroup#WHERE} —— 热侧条件参数（主键下界、主键上界、水位线时间）；</li>
 *   <li>{@link ParamGroup#COLD_WHERE} —— 冷侧条件参数（主键下界、主键上界、批次 ID）。</li>
 * </ul>
 * 每个方言在构造 SQL 时，必须按照其 {@link ParamPlan} 声明的顺序放置占位符，
 * 引擎据此绑定，从而保证参数与占位符严格对应。
 *
 * <p>实现要求：
 * <ul>
 *   <li>所有标识符必须用方言对应的引用符包裹；</li>
 *   <li>用户输入（schema/table/column）不得直接拼接，除非经 {@link #quoteIdentifier} 处理；</li>
 *   <li>时间参数一律用绑定参数，不拼字面量。</li>
 * </ul>
 */
public interface DbDialect {

    /** 归档批次 ID 列名。 */
    String COL_BATCH_ID = "ARCHIVE_BATCH_ID";

    /** 归档时间戳列名。 */
    String COL_ARCHIVED_AT = "ARCHIVED_AT";

    /** 参数组。 */
    enum ParamGroup { BATCH, WHERE, COLD_WHERE }

    /** 参数组顺序声明。 */
    record ParamPlan(List<ParamGroup> groups) {
        public ParamPlan {
            groups = List.copyOf(groups);
        }
        public static ParamPlan of(ParamGroup... g) { return new ParamPlan(List.of(g)); }
    }

    /**
     * 一条待执行的 SQL 及其参数计划。
     *
     * @param sql   SQL 文本
     * @param plan  参数组顺序，顺序必须与 SQL 中 {@code ?} 的出现顺序一致
     */
    record SqlStatement(String sql, ParamPlan plan) {}

    /** 方言标识。 */
    String name();

    /** 显示名，用于控制台展示。 */
    String displayName();

    /** 标识符引用符。 */
    String quoteChar();

    /** 引用标识符。 */
    default String quoteIdentifier(String identifier) {
        if (identifier == null || identifier.isEmpty()) return identifier;
        String q = quoteChar();
        return q + identifier.replace(q, q + q) + q;
    }

    /** 限定名 schema.table。 */
    default String qualify(String schema, String table) {
        if (schema == null || schema.isBlank()) return quoteIdentifier(table);
        return quoteIdentifier(schema) + "." + quoteIdentifier(table);
    }

    // ── 参数绑定约定 ───────────────────────────────────────────────────────

    /**
     * 绑定时间参数。
     *
     * <p><b>为什么需要方言各自决定</b>：绝大多数库有原生时间类型，用
     * {@code setTimestamp} 绑定即可；但 SQLite 没有原生时间类型，
     * JDBC 驱动会把 {@code Timestamp} 落成整数毫秒，而源表的 TEXT 时间列
     * 与整数比较时 SQLite 规定「TEXT 恒大于 INTEGER」，
     * 于是 {@code created_at < ?} 永远为假，归档会静默搬运 0 行。
     *
     * <p>因此：源表时间列的存储形态由方言负责对齐 —— 方言知道本库时间列
     * 长什么样，就用什么形态去绑定参数。
     *
     * @param ps    预编译语句
     * @param index 参数序号（从 1 开始）
     * @param value 时间值
     */
    default void setTimeParam(PreparedStatement ps, int index, LocalDateTime value)
            throws SQLException {
        ps.setTimestamp(index, java.sql.Timestamp.valueOf(value));
    }

    /**
     * 从结果集中读取时间值。
     *
     * <p>与 {@link #setTimeParam} 成对使用：写入时用什么形态，读取时就得能读回来。
     */
    default LocalDateTime readTime(java.sql.ResultSet rs, int index) throws SQLException {
        java.sql.Timestamp ts = rs.getTimestamp(index);
        return ts == null ? null : ts.toLocalDateTime();
    }

    /**
     * 归档元数据列定义（列名 → DDL 类型），用于创建冷表。
     *
     * <p><b>顺序敏感</b>：返回 Map 的迭代顺序即冷表的建表列顺序，
     * 实现必须返回<b>插入有序</b>的 Map（如 {@link java.util.LinkedHashMap}）。
     * {@code Map.of(...)} 的迭代顺序在 JVM 内是随机化的，
     * 用它会让冷表列顺序每次运行都可能不同 —— 按位置读写时会整体错位。
     */
    default Map<String, String> extraColumnDefinitions() {
        Map<String, String> m = new java.util.LinkedHashMap<>();
        m.put(COL_BATCH_ID, "VARCHAR(40) NOT NULL");
        m.put(COL_ARCHIVED_AT, "TIMESTAMP NOT NULL");
        return m;
    }

    /** 归档元数据列名（顺序固定，必须与 {@link #extraColumnDefinitions()} 一致）。 */
    default List<String> extraColumnNames() {
        return List.of(COL_BATCH_ID, COL_ARCHIVED_AT);
    }

    // ── 元数据 ─────────────────────────────────────────────────────────────

    /** 探测表元数据。 */
    TableMeta inspect(java.sql.Connection connection, String schema, String table);

    /** 列出 schema 下的所有表。 */
    List<TableMeta> listTables(java.sql.Connection connection, String schema);

    /** 探测兼容模式（用于分支选择），无法探测时返回 null。 */
    default String detectCompatMode(java.sql.Connection connection) { return null; }

    // ── DDL ────────────────────────────────────────────────────────────────

    /**
     * 创建冷 schema 的 SQL。
     *
     * @param connection 目标库连接：部分方言需要据此推导冷端物理位置
     *                   （如 SQLite 的冷库是同目录下的独立 .db 文件）
     */
    String buildCreateSchemaSql(java.sql.Connection connection, String schema);

    /** 创建冷表的 SQL：结构 = 源表业务列 + 归档元数据列。 */
    String buildCreateColdTableSql(TableMeta meta, String coldSchema, String coldTable,
                                   Map<String, String> extraColumns);

    /** 创建索引的 SQL。 */
    String buildCreateIndexSql(String schema, String table, String indexName,
                               List<String> columns, boolean unique);

    // ── 数据搬运 ───────────────────────────────────────────────────────────

    /**
     * 构建幂等复制语句序列（DB 端集合运算，数据不出库）。
     *
     * <p>语义：把源表中满足 {@code hotWhere} 的行写入冷表，主键冲突时覆盖为新值。
     * 多条语句（如 Oracle 族两步法）在同一事务内按序执行。
     *
     * @param hotWhere     热侧 WHERE 子句（不含 WHERE 关键字），占位符对应 {@link ParamGroup#WHERE}
     * @param columnList   参与搬运的业务列（源冷同名）
     * @param extraColumns 归档元数据列名
     */
    List<SqlStatement> buildUpsertCopySql(TableMeta meta, String coldSchema, String coldTable,
                                          List<String> columnList, List<String> extraColumns,
                                          String hotWhere);

    /**
     * 构建校验 SQL：热冷两侧双向差集行数。
     *
     * <p>返回<b>两条</b>语句，引擎分别执行并把结果相加：
     * <ul>
     *   <li>第 1 条：热侧 − 冷侧（热表有、冷表没有的行），参数顺序 WHERE → COLD_WHERE；</li>
     *   <li>第 2 条：冷侧 − 热侧（冷表有、热表没有的行），参数顺序 COLD_WHERE → WHERE。</li>
     * </ul>
     *
     * <p><b>为什么必须拆成两条</b>：若把两个方向合并成一条 SQL，
     * 热侧与冷侧子句会各出现两次，同一组占位符随之重复出现；
     * 而 JDBC 预处理语句的占位符按位置一一对应，
     * 合并写法必然参数错位 —— 表现为「校验恒为 0」，即最危险的假通过。
     * 拆开后每条语句的每组占位符只出现一次，与参数计划严格对应。
     *
     * @param hotWhere  热侧 WHERE 子句，占位符对应 {@link ParamGroup#WHERE}
     * @param coldWhere 冷侧 WHERE 子句，占位符对应 {@link ParamGroup#COLD_WHERE}
     */
    List<SqlStatement> buildVerifySetDiffSqls(TableMeta meta, String coldSchema, String coldTable,
                                              List<String> columnList, String hotWhere, String coldWhere);

    /** 构建按主键查询单行的 SQL（抽样校验用）。参数顺序与主键列顺序一致。 */
    String buildSelectByPkSql(TableMeta meta, String coldSchema, String coldTable,
                              List<String> columnList);

    /** 构建热侧取样 SQL（limit 行）。参数：热侧条件参数。 */
    String buildSampleRowsSql(TableMeta meta, List<String> columnList,
                              String hotWhere, int limit);

    /** 构建删除 SQL：删除源表中满足 hotWhere 的行。参数：热侧条件参数。 */
    String buildDeleteSql(TableMeta meta, String hotWhere);

    /** 构建统计行数 SQL。 */
    String buildCountSql(String schema, String table, String where);

    // ── 能力声明 ───────────────────────────────────────────────────────────

    /** 集合运算中是否支持 LOB 列。false 时该表降级为逐行搬运。 */
    boolean supportsLobInSetOp();

    /** 是否支持 SKIP LOCKED。 */
    boolean supportsSkipLocked();

    /** UPSERT 风格，用于控制台展示与文档生成。 */
    UpsertStyle upsertStyle();

    /** 集合差语法名称。 */
    String setDifferenceSyntax();

    /** 冷 schema 的概念名称（SCHEMA / DATABASE / USER）。 */
    String schemaConcept();
}
