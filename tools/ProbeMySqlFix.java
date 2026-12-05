import com.archiver.core.dialect.MySqlDialect;
import com.archiver.core.model.ArchiveChunk;
import com.archiver.core.model.ArchiveTask;
import com.archiver.core.engine.ChunkExecutor;
import com.archiver.core.spi.DbDialect;
import com.archiver.core.spi.TableMeta;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;

/**
 * MySQL 方言真机验证探针。
 *
 * <p><b>零生产写入</b>：热表与冷表全部用<b>会话级 TEMPORARY 表</b>承载，
 * 生产表 {@code itmsv2alarmforward.alarm_event_detail} 只做 SELECT 读取。
 * 连接关闭时 MySQL 自动销毁所有临时表，服务器上不残留任何对象。
 *
 * <p>验证内容：
 * <ol>
 *   <li>方言元数据探测 + 列类型细节（长度、精度、nullable）；</li>
 *   <li>冷表 DDL 能否在 utf8mb4 下建出来（VARCHAR 长度问题）；</li>
 *   <li>冷表是否继承源表字符集/排序规则；</li>
 *   <li>ON DUPLICATE KEY UPDATE 引用派生表别名 dt.* 是否成立（1054 问题）；</li>
 *   <li>双向差集校验 SQL 是否可执行、差异是否为 0（1064 问题）；</li>
 *   <li>删除语句是否只删归档窗口内的行。</li>
 * </ol>
 */
public class ProbeMySqlFix {

    private static final String USER = "root";
    private static final String DB = "itmsv2alarmforward";
    private static final String SRC = "alarm_event_detail";

    /** 会话内临时表名：与生产表同库同名空间，临时表会遮蔽同名基表。 */
    private static final String T_HOT = "tmp_arc_hot";
    private static final String T_COLD = "tmp_arc_cold";

    public static void main(String[] args) throws Exception {
        String url = ProbeCredentials.jdbcUrl();
        boolean allOk = true;
        try (Connection conn = DriverManager.getConnection(url, USER, ProbeCredentials.password())) {            MySqlDialect d = new MySqlDialect();

            section("0. 服务器关键参数");
            allOk &= scalar(conn, "@@version", r -> System.out.println("   version = " + r));
            allOk &= scalar(conn, "@@explicit_defaults_for_timestamp",
                    r -> System.out.println("   explicit_defaults_for_timestamp = " + r));
            allOk &= scalar(conn, "@@time_zone", r -> System.out.println("   time_zone = " + r));
            allOk &= scalar(conn, "@@sql_mode", r -> System.out.println("   sql_mode = " + r));

            section("1. 元数据探测（生产表，只读）");
            TableMeta meta = d.inspect(conn, DB, SRC);
            System.out.println("   表: " + meta.schema() + "." + meta.table());
            System.out.println("   主键: " + meta.primaryKeys());
            System.out.println("   表级属性: " + meta.options());
            System.out.println("   列细节:");
            for (TableMeta.ColumnMeta cm : meta.columns()) {
                System.out.println(String.format("     %-24s jdbc=%-8d type=%-12s size=%-6d digits=%-3d nullable=%s",
                        cm.name(), cm.jdbcType(), cm.typeName(), cm.size(), cm.decimalDigits(), cm.nullable()));
            }

            section("2. 冷表 DDL 生成 + 临时表建表");
            // 冷表 DDL：源表结构 + 归档元数据列；把 CREATE TABLE 换成 TEMPORARY TABLE，
            // 并把目标名指向会话临时表，从而在真实 MySQL 上验证 DDL 与字符集继承。
            String ddl = d.buildCreateColdTableSql(meta, DB, T_COLD, d.extraColumnDefinitions())
                    .replace("CREATE TABLE IF NOT EXISTS", "CREATE TEMPORARY TABLE IF NOT EXISTS");
            System.out.println(indent(ddl));
            try (Statement st = conn.createStatement()) {
                st.execute(ddl);
                System.out.println("   ✓ 冷表 DDL 执行成功");
            } catch (SQLException e) {
                allOk = false;
                System.out.println("   ✗ 冷表 DDL 失败: " + e.getMessage());
            }

            // 冷表是否继承字符集
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SHOW CREATE TABLE `" + DB + "`.`" + T_COLD + "`")) {
                if (rs.next()) {
                    String create = rs.getString(2);
                    System.out.println("   冷表实际定义:");
                    System.out.println(indent(create));
                    boolean cs = create.contains("utf8mb4");
                    boolean coll = create.contains("utf8mb4_general_ci");
                    System.out.println((cs ? "   ✓" : "   ✗") + " 字符集继承 utf8mb4");
                    System.out.println((coll ? "   ✓" : "   ✗") + " 排序规则继承 utf8mb4_general_ci");
                    allOk &= cs && coll;
                    if (create.contains("COMPRESSED")) {
                        System.out.println("   ✗ 出现了硬编码 COMPRESSED 行格式");
                        allOk = false;
                    }
                }
            } catch (SQLException e) {
                allOk = false;
                System.out.println("   ✗ SHOW CREATE TABLE 失败: " + e.getMessage());
            }

            section("3. 构造临时热表（从生产表只读复制）");
            try (Statement st = conn.createStatement()) {
                st.execute("DROP TEMPORARY TABLE IF EXISTS `" + T_HOT + "`");
                st.execute("CREATE TEMPORARY TABLE `" + T_HOT + "` LIKE `" + DB + "`.`" + SRC + "`");
                st.execute("INSERT INTO `" + T_HOT + "` SELECT * FROM `" + DB + "`.`" + SRC + "`");
            }
            long srcRows = count(conn, "`" + DB + "`.`" + SRC + "`");
            long hotRows = count(conn, "`" + DB + "`.`" + T_HOT + "`");
            System.out.println("   生产表行数 = " + srcRows + "，临时热表行数 = " + hotRows);

            // 把临时热表前 12 行的 CreatedAt 改到 200 天前，
            // 制造「确定超过保留期」的历史数据，让归档必然搬运行数
            try (Statement st = conn.createStatement()) {
                st.execute("UPDATE `" + T_HOT + "` SET `CreatedAt` = DATE_SUB(NOW(), INTERVAL 200 DAY) "
                        + "ORDER BY `Id` LIMIT 12");
            }
            long aged = 0;
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM `" + DB + "`.`" + T_HOT + "` WHERE `CreatedAt` < DATE_SUB(NOW(), INTERVAL 90 DAY)");
                 ResultSet rs = ps.executeQuery()) {
                if (rs.next()) aged = rs.getLong(1);
            }
            System.out.println("   其中超过保留期（90 天）的行数 = " + aged);

            // 临时热表的元数据：把 schema/table 换成临时表，其余列信息沿用
            TableMeta hotMeta = new TableMeta(DB, T_HOT, meta.columns(), meta.primaryKeys(),
                    meta.indexes(), meta.partitioned(), meta.options());

            section("4. 生成归档 SQL（修复后）");
            String pk = meta.singlePrimaryKey();
            String timeCol = pickTimeColumn(meta);
            System.out.println("   主键列 = " + pk + "，归档时间列 = " + timeCol);
            String where = "`" + pk + "` BETWEEN ? AND ? AND `" + timeCol + "` < ?";
            List<DbDialect.SqlStatement> ups = d.buildUpsertCopySql(hotMeta, DB, T_COLD,
                    hotMeta.businessColumns(), d.extraColumnNames(), where);
            for (DbDialect.SqlStatement s : ups) {
                System.out.println(indent(s.sql()));
                System.out.println("   参数组: " + s.plan().groups());
            }
            List<DbDialect.SqlStatement> vfy = d.buildVerifySetDiffSqls(hotMeta, DB, T_COLD,
                    hotMeta.businessColumns(), where,
                    "`" + pk + "` BETWEEN ? AND ? AND `ARCHIVE_BATCH_ID` = ?");
            for (DbDialect.SqlStatement s : vfy) {
                System.out.println(indent(s.sql()));
                System.out.println("   参数组: " + s.plan().groups());
            }
            String del = d.buildDeleteSql(hotMeta, where);
            System.out.println(indent(del));

            section("5. 执行 copy → verify → delete（全在临时表上）");
            ArchiveTask task = ArchiveTask.builder()
                    .taskId("probe").name("probe")
                    .hotSchema(DB).hotTable(T_HOT)
                    .coldSchema(DB).coldTable(T_COLD)
                    .archiveTimeColumn(timeCol)
                    .retentionDays(90)
                    .cutoffTs(LocalDateTime.now().minusDays(90))
                    .pkColumn(pk)
                    .pkType(ArchiveTask.PkType.NUMERIC)
                    .columns(hotMeta.businessColumns())
                    .chunkSize(1000)
                    .verifyMode(ArchiveTask.VerifyMode.SET_DIFF)
                    .deleteEnabled(true)
                    .build();

            ArchiveChunk chunk = ArchiveChunk.builder()
                    .taskId("probe").chunkId("c0").shardNo(0)
                    .rangeLo("0").rangeHi("999999999")
                    .build();

            ChunkExecutor executor = new ChunkExecutor(d);
            conn.setAutoCommit(false);
            try {
                ChunkExecutor.Result r = executor.execute(conn, hotMeta, task, chunk, "probe-batch");
                conn.commit();
                System.out.println("   ✓ 归档分片执行成功: 搬移 " + r.movedRows()
                        + " 行，删除 " + r.deletedRows() + " 行，" + r.detail());
            } catch (Exception e) {
                conn.rollback();
                allOk = false;
                System.out.println("   ✗ 归档分片失败: " + e.getMessage());
                Throwable cause = e.getCause();
                while (cause != null) {
                    System.out.println("     caused by: " + cause.getMessage());
                    cause = cause.getCause();
                }
            } finally {
                conn.setAutoCommit(true);
            }

            section("6. 结果核对");
            long coldRows = count(conn, "`" + DB + "`.`" + T_COLD + "`");
            long hotLeft = count(conn, "`" + DB + "`.`" + T_HOT + "`");
            long prodRows = count(conn, "`" + DB + "`.`" + SRC + "`");
            System.out.println("   冷表(临时)行数 = " + coldRows);
            System.out.println("   热表(临时)剩余 = " + hotLeft);
            System.out.println("   生产表行数     = " + prodRows + "（应与最初一致，未被改动）");
            allOk &= (prodRows == srcRows);
            allOk &= (coldRows + hotLeft == srcRows);
            allOk &= (coldRows == aged);
            System.out.println((coldRows == aged ? "   ✓" : "   ✗")
                    + " 冷表行数应等于超过保留期的行数（" + aged + "）");

            section("7. 冷表列顺序（批次列必须在最后且类型正确）");
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SHOW COLUMNS FROM `" + DB + "`.`" + T_COLD + "`")) {
                while (rs.next()) {
                    System.out.println(String.format("     %-24s %-14s null=%-4s key=%-4s default=%s",
                            rs.getString("Field"), rs.getString("Type"), rs.getString("Null"),
                            rs.getString("Key"), rs.getString("Default")));
                }
            } catch (SQLException e) {
                System.out.println("   SHOW COLUMNS 失败: " + e.getMessage());
            }

            section("8. 中文往返验证（字符集继承的直接效果）");
            // 生产表 EventId 为 NOT NULL，插入测试行时必须带上
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO `" + T_HOT + "` (`Id`, `EventId`, `AlarmType`, `CreatedAt`) "
                            + "VALUES (999999901, '中文事件-测试', 'TEST', NOW())")) {
                ps.executeUpdate();
            }
            ArchiveChunk c2 = ArchiveChunk.builder()
                    .taskId("probe").chunkId("c1").shardNo(1)
                    .rangeLo("999999901").rangeHi("999999901")
                    .build();
            ArchiveTask task2 = task.toBuilder().cutoffTs(LocalDateTime.now().plusDays(1)).build();
            conn.setAutoCommit(false);
            try {
                executor.execute(conn, hotMeta, task2, c2, "probe-cn");
                conn.commit();
                System.out.println("   ✓ 中文行归档分片执行成功");
            } catch (Exception e) {
                conn.rollback();
                allOk = false;
                System.out.println("   ✗ 中文搬运分片失败: " + e.getMessage());
            } finally {
                conn.setAutoCommit(true);
            }
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "SELECT `EventId` FROM `" + DB + "`.`" + T_COLD + "` WHERE `" + pk + "` = 999999901");
                 ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String v = rs.getString(1);
                    boolean ok = "中文事件-测试".equals(v);
                    System.out.println((ok ? "   ✓" : "   ✗") + " 冷表中文往返: " + v);
                    allOk &= ok;
                } else {
                    System.out.println("   ✗ 冷表未找到中文行");
                    allOk = false;
                }
            } catch (SQLException e) {
                allOk = false;
                System.out.println("   ✗ 中文校验查询失败: " + e.getMessage());
            }

            section("9. 时间参数绑定形态（不得引入时区偏移）");
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM `" + DB + "`.`" + SRC + "` WHERE `CreatedAt` < ?")) {
                LocalDateTime cutoff = LocalDateTime.now().minusDays(90);
                ps.setString(1, cutoff.format(java.time.format.DateTimeFormatter
                        .ofPattern("yyyy-MM-dd HH:mm:ss")));
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    System.out.println("   按文本绑定水位线 " + cutoff + " → 命中 " + rs.getLong(1) + " 行");
                }
            }
        }
        System.out.println();
        System.out.println(allOk ? "==== 全部通过 ====" : "==== 存在失败项 ====");
    }

    // ── 辅助 ───────────────────────────────────────────────────────────────

    private static String pickTimeColumn(TableMeta meta) {
        for (String c : meta.businessColumns()) {
            if (c.equalsIgnoreCase("CreatedAt")) return c;
        }
        for (String c : meta.businessColumns()) {
            TableMeta.ColumnMeta cm = meta.column(c);
            if (cm.isTimestamp()) return c;
        }
        return meta.businessColumns().get(0);
    }

    private static long count(Connection c, String table) throws SQLException {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return rs.next() ? rs.getLong(1) : -1;
        }
    }

    private static boolean scalar(Connection c, String expr, java.util.function.Consumer<String> out)
            throws SQLException {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT " + expr)) {
            if (rs.next()) {
                out.accept(rs.getString(1));
                return true;
            }
        }
        return false;
    }

    private static void section(String title) {
        System.out.println();
        System.out.println("== " + title + " ==");
    }

    private static String indent(String s) {
        return "   " + s.replace("\n", "\n   ");
    }
}
