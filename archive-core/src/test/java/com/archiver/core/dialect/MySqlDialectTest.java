package com.archiver.core.dialect;

import com.archiver.core.spi.DbDialect;
import com.archiver.core.spi.TableMeta;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MySQL 方言回归测试。
 *
 * <p>本类固化的每一条断言都对应一个<b>在 MySQL 8.0.40 真机上真实报过的错</b>，
 * 不是风格偏好测试：任何一条断言被改写，都意味着可能把一个线上会炸的 SQL 放回去。
 */
class MySqlDialectTest {

    private final MySqlDialect dialect = new MySqlDialect();

    /** 模拟真机 itmsv2alarmforward.alarm_event_detail 的结构。 */
    private TableMeta meta() {
        List<TableMeta.ColumnMeta> cols = List.of(
                new TableMeta.ColumnMeta("Id", java.sql.Types.BIGINT, "BIGINT", 19, 0, false, false),
                new TableMeta.ColumnMeta("DeviceName", java.sql.Types.VARCHAR, "VARCHAR", 128, 0, true, false),
                new TableMeta.ColumnMeta("Remark", java.sql.Types.VARCHAR, "VARCHAR", 512, 0, true, false),
                new TableMeta.ColumnMeta("CreatedAt", java.sql.Types.TIMESTAMP, "DATETIME", 23, 3, false, false));
        Map<String, String> options = Map.of(
                MySqlDialect.OPT_CHARSET, "utf8mb4",
                MySqlDialect.OPT_COLLATION, "utf8mb4_general_ci",
                MySqlDialect.OPT_ROW_FORMAT, "Dynamic");
        return new TableMeta("itmsv2alarmforward", "alarm_event_detail", cols,
                List.of("Id"), List.of(), false, options);
    }

    // ── 缺陷 1：ON DUPLICATE KEY UPDATE 引用 dt.ARCHIVE_BATCH_ID ──────────

    @Test
    @DisplayName("M-01 批次列必须在派生表内部产出：dt. 引用的列必须全部存在于派生表")
    void batchColumnsExistInDerivedTable() {
        TableMeta meta = meta();
        List<String> cols = meta.businessColumns();
        DbDialect.SqlStatement st = dialect.buildUpsertCopySql(meta, "arc_cold", "alarm_event_detail",
                cols, dialect.extraColumnNames(), "`Id` BETWEEN ? AND ?").get(0);

        String sql = st.sql();
        // 派生表内部必须自行产出两个批次列
        assertTrue(sql.contains("? AS `ARCHIVE_BATCH_ID`"),
                "批次列必须在派生表内部用 ? AS <列名> 产出，否则 ON DUPLICATE KEY UPDATE 的 dt. 引用会报 1054");
        assertTrue(sql.contains("? AS `ARCHIVED_AT`"), "归档时刻列同样必须在派生表内部产出");

        // 派生表里 SELECT 的列集合 = 业务列 + 批次列
        String derived = sql.substring(sql.indexOf("FROM ("), sql.indexOf(") AS dt"));
        for (String c : cols) {
            assertTrue(derived.contains("`" + c + "`"), "派生表必须包含业务列 " + c);
        }
        assertTrue(derived.contains("`ARCHIVE_BATCH_ID`"));
        assertTrue(derived.contains("`ARCHIVED_AT`"));

        // 外层 SELECT 的每一列都必须带 dt. 前缀
        String outer = sql.substring(sql.indexOf("SELECT dt."), sql.indexOf("FROM ("));
        for (String c : cols) {
            assertTrue(outer.contains("dt.`" + c + "`"),
                    "外层 SELECT 的列必须带 dt. 前缀，否则会解析到错误的作用域: " + outer);
        }
    }

    @Test
    @DisplayName("M-02 复制语句的参数组顺序为 BATCH → WHERE")
    void upsertParamOrder() {
        TableMeta meta = meta();
        DbDialect.SqlStatement st = dialect.buildUpsertCopySql(meta, "arc_cold", "alarm_event_detail",
                meta.businessColumns(), dialect.extraColumnNames(), "`Id` BETWEEN ? AND ?").get(0);
        assertEquals(List.of(DbDialect.ParamGroup.BATCH, DbDialect.ParamGroup.WHERE), st.plan().groups());
        // 派生表内部先出批次参数，热侧条件参数在其后
        assertTrue(st.sql().indexOf("? AS `ARCHIVE_BATCH_ID`") < st.sql().indexOf("BETWEEN ? AND ?"),
                "批次参数必须排在热侧条件参数之前");
    }

    // ── 缺陷 2：校验 SQL 出现两个 WHERE ──────────────────────────────────

    @Test
    @DisplayName("M-03 校验 SQL 不得出现两个连续 WHERE")
    void verifySqlHasSingleWhere() {
        TableMeta meta = meta();
        List<DbDialect.SqlStatement> stmts = dialect.buildVerifySetDiffSqls(meta, "arc_cold",
                "alarm_event_detail", meta.businessColumns(),
                "`Id` BETWEEN ? AND ?", "`Id` BETWEEN ? AND ? AND `ARCHIVE_BATCH_ID` = ?");

        for (DbDialect.SqlStatement st : stmts) {
            String sql = st.sql();
            assertFalse(sql.matches("(?s).*WHERE\\s+WHERE\\b.*"),
                    "不允许 WHERE 紧跟 WHERE（1064 语法错误）: " + sql);
        }
    }

    @Test
    @DisplayName("M-04 双向差集拆成两条语句，占位符数与参数组严格对应")
    void verifyStatementsSplitAndParamsAligned() {
        TableMeta meta = meta();
        String hotWhere = "`Id` BETWEEN ? AND ? AND `CreatedAt` < ?";
        String coldWhere = "`Id` BETWEEN ? AND ? AND `ARCHIVE_BATCH_ID` = ?";
        List<DbDialect.SqlStatement> stmts = dialect.buildVerifySetDiffSqls(meta, "arc_cold",
                "alarm_event_detail", meta.businessColumns(), hotWhere, coldWhere);

        assertEquals(2, stmts.size(), "双向差集必须是两条独立语句");
        assertEquals(List.of(DbDialect.ParamGroup.WHERE, DbDialect.ParamGroup.COLD_WHERE),
                stmts.get(0).plan().groups());
        assertEquals(List.of(DbDialect.ParamGroup.COLD_WHERE, DbDialect.ParamGroup.WHERE),
                stmts.get(1).plan().groups());

        // 两侧条件都必须出现在同一条语句里：热侧 3 个 + 冷侧 3 个 = 6 个占位符
        assertEquals(6, countPlaceholders(stmts.get(0).sql()),
                "第 1 条必须同时含热侧与冷侧条件，否则参数组与占位符数不匹配");
        assertEquals(6, countPlaceholders(stmts.get(1).sql()),
                "第 2 条必须同时含冷侧与热侧条件");
    }

    /**
     * 真机回归：早期版本第 1 条只写了热侧条件，却声明了两组参数计划，
     * 表现为 “Parameter index out of range (4 > 3)”，校验语句根本执行不了。
     */
    @Test
    @DisplayName("M-10 每条语句的占位符数必须等于其参数组所需参数数")
    void placeholderCountMatchesParamPlan() {
        TableMeta meta = meta();
        String hotWhere = "`Id` BETWEEN ? AND ? AND `CreatedAt` < ?";
        String coldWhere = "`Id` BETWEEN ? AND ? AND `ARCHIVE_BATCH_ID` = ?";

        List<DbDialect.SqlStatement> verify = dialect.buildVerifySetDiffSqls(meta, "arc_cold",
                "alarm_event_detail", meta.businessColumns(), hotWhere, coldWhere);
        for (DbDialect.SqlStatement st : verify) {
            // WHERE 组 3 个参数（主键下界、上界、水位线），COLD_WHERE 组 3 个（下界、上界、批次）
            int expected = st.plan().groups().size() * 3;
            assertEquals(expected, countPlaceholders(st.sql()),
                    "占位符数与参数计划不符，执行时会抛 Parameter index out of range: " + st.sql());
        }
    }

    @Test
    @DisplayName("M-11 校验 SQL 的内外层列引用不产生歧义：两侧各自包一层派生表")
    void verifySqlUsesDerivedTables() {
        TableMeta meta = meta();
        List<DbDialect.SqlStatement> stmts = dialect.buildVerifySetDiffSqls(meta, "arc_cold",
                "alarm_event_detail", meta.businessColumns(),
                "`Id` BETWEEN ? AND ?", "`Id` BETWEEN ? AND ? AND `ARCHIVE_BATCH_ID` = ?");
        for (DbDialect.SqlStatement st : stmts) {
            assertTrue(st.sql().contains(") h") || st.sql().contains(") c"),
                    "两侧应各自包一层派生表，避免内外层同名列歧义: " + st.sql());
        }
    }

    // ── 缺陷 3：VARCHAR 丢长度 ───────────────────────────────────────────

    @Test
    @DisplayName("M-05 字符类型必须保留长度")
    void varcharKeepsLength() {
        TableMeta meta = meta();
        String ddl = dialect.buildCreateColdTableSql(meta, "arc_cold", "alarm_event_detail",
                dialect.extraColumnDefinitions());
        assertTrue(ddl.contains("`DeviceName` VARCHAR(128)"), "VARCHAR 必须带长度:\n" + ddl);
        assertTrue(ddl.contains("`Remark` VARCHAR(512)"), "VARCHAR 必须带长度:\n" + ddl);
        assertFalse(ddl.contains("`DeviceName` VARCHAR "), "不能出现无长度 VARCHAR:\n" + ddl);
    }

    // ── 缺陷 4：冷表未继承字符集 / 行格式硬编码 ───────────────────────────

    @Test
    @DisplayName("M-06 冷表继承源表字符集与排序规则")
    void coldTableInheritsCharset() {
        TableMeta meta = meta();
        String ddl = dialect.buildCreateColdTableSql(meta, "arc_cold", "alarm_event_detail",
                dialect.extraColumnDefinitions());
        assertTrue(ddl.contains("CHARACTER SET utf8mb4"), "冷表必须继承字符集:\n" + ddl);
        assertTrue(ddl.contains("COLLATE utf8mb4_general_ci"), "冷表必须继承排序规则:\n" + ddl);
    }

    @Test
    @DisplayName("M-07 Dynamic 行格式不写死 ROW_FORMAT，压缩格式不得硬编码 COMPRESSED")
    void rowFormatNotHardcoded() {
        TableMeta meta = meta();
        String ddl = dialect.buildCreateColdTableSql(meta, "arc_cold", "alarm_event_detail",
                dialect.extraColumnDefinitions());
        assertFalse(ddl.contains("COMPRESSED"), "不得硬编码 COMPRESSED 行格式:\n" + ddl);
        assertFalse(ddl.contains("ROW_FORMAT"), "源表为 Dynamic 时不应写 ROW_FORMAT:\n" + ddl);
    }

    @Test
    @DisplayName("M-08 MySQL 用 DATABASE 概念：冷端建库语句是 CREATE DATABASE")
    void coldSchemaIsDatabase() {
        assertEquals("DATABASE", dialect.schemaConcept());
        assertEquals("CREATE DATABASE IF NOT EXISTS `arc_cold`",
                dialect.buildCreateSchemaSql(null, "arc_cold"));
    }

    @Test
    @DisplayName("M-09 冷表主键与源表一致")
    void coldTableKeepsPrimaryKey() {
        TableMeta meta = meta();
        String ddl = dialect.buildCreateColdTableSql(meta, "arc_cold", "alarm_event_detail",
                dialect.extraColumnDefinitions());
        assertTrue(ddl.contains("PRIMARY KEY (`Id`)"), "冷表必须保留源表主键:\n" + ddl);
    }

    @Test
    @DisplayName("M-12 时间参数按文本绑定：不得走 setTimestamp，避免时区换算偏移")
    void timeParamBoundAsText() throws Exception {
        // 真机回归：setTimestamp 会按连接时区做换算，DATETIME 列存的是墙上时间，
        // 换算后水位线会凭空偏移一个时差（东八区部署时正好差 8 小时）。
        RecordingPreparedStatement rec = new RecordingPreparedStatement();
        LocalDateTime value = LocalDateTime.of(2026, 12, 5, 10, 30, 15);
        dialect.setTimeParam(rec.proxy(), 1, value);

        assertEquals("2026-12-05 10:30:15", rec.stringValue,
                "时间参数必须按 'yyyy-MM-dd HH:mm:ss' 文本绑定，不做时区换算");
        assertFalse(rec.timestampCalled, "不得调用 setTimestamp");
    }

    @Test
    @DisplayName("M-13 归档元数据列用 DATETIME 而非 TIMESTAMP（避开 2038 上限与隐式换算）")
    void extraColumnsUseDatetime() {
        Map<String, String> extras = dialect.extraColumnDefinitions();
        assertTrue(extras.get("ARCHIVED_AT").startsWith("DATETIME"),
                "ARCHIVED_AT 应为 DATETIME，实际为 " + extras.get("ARCHIVED_AT"));
        assertEquals("VARCHAR(40) NOT NULL", extras.get("ARCHIVE_BATCH_ID"));
    }

    /** 记录参数绑定的伪 PreparedStatement（用动态代理，避免实现几十个抽象方法）。 */
    private static final class RecordingPreparedStatement implements java.lang.reflect.InvocationHandler {
        String stringValue;
        boolean timestampCalled;

        java.sql.PreparedStatement proxy() {
            return (java.sql.PreparedStatement) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(),
                    new Class<?>[]{java.sql.PreparedStatement.class},
                    this);
        }

        @Override
        public Object invoke(Object p, java.lang.reflect.Method m, Object[] args) {
            String n = m.getName();
            if (n.equals("setString")) {
                this.stringValue = (String) args[1];
                return null;
            }
            if (n.equals("setTimestamp")) {
                this.timestampCalled = true;
                return null;
            }
            if (n.equals("setObject") || n.equals("setNull")) return null;
            Class<?> rt = m.getReturnType();
            if (rt == boolean.class) return false;
            if (rt == int.class) return 0;
            if (rt == long.class) return 0L;
            return null;
        }
    }

    private int countPlaceholders(String sql) {
        int n = 0;
        for (int i = 0; i < sql.length(); i++) {
            if (sql.charAt(i) == '?') n++;
        }
        return n;
    }
}
