
import com.archiver.core.dialect.MySqlDialect;
import com.archiver.core.engine.ChunkExecutor;
import com.archiver.core.model.ArchiveChunk;
import com.archiver.core.model.ArchiveTask;
import com.archiver.core.spi.DbDialect;
import com.archiver.core.spi.TableMeta;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * 只读探针：用修复后的方言在真机 MySQL 上执行「按时间窗分片」的双向差集 SQL。
 *
 * <p>目的：
 * <ul>
 *   <li>验证 MySQL 的 SET_DIFF 形态在 TIME 模式下 SQL 语法正确、参数不错位
 *       （此前该形态只在 PK_RANGE 模式下被验证过）；</li>
 *   <li>对比「旧冷侧条件（仅批次）」与「新冷侧条件（批次 + 时间窗）」的差异来源。</li>
 * </ul>
 *
 * <p>本探针只执行 SELECT，不修改任何业务数据。
 */
public class ProbeVerifySqlOnMysql {

    private static final String URL = ProbeCredentials.jdbcUrl("itmsv2cnpc");

    private static final String BATCH = "067cfffe0d7e";
    private static final LocalDateTime TIME_LO = LocalDateTime.parse("2025-07-20T16:18:44");
    private static final LocalDateTime TIME_HI = LocalDateTime.parse("2025-08-19T16:18:44");
    private static final LocalDateTime CUTOFF = LocalDateTime.parse("2026-09-06T18:21:10");

    public static void main(String[] args) throws Exception {
        Properties props = new Properties();
        props.setProperty("user", ProbeCredentials.user());
        props.setProperty("password", ProbeCredentials.password());

        MySqlDialect dialect = new MySqlDialect();
        try (Connection conn = DriverManager.getConnection(URL, props)) {
            TableMeta meta = dialect.inspect(conn, "itmsv2cnpc", "实体_状态_历史");
            List<String> columns = meta.businessColumns();
            System.out.println("源表列数: " + columns.size() + "，主键: " + meta.primaryKeys());

            ArchiveTask task = ArchiveTask.builder()
                    .taskId("probe").name("实体_状态_历史 归档")
                    .datasourceId("ds")
                    .hotSchema("itmsv2cnpc").hotTable("实体_状态_历史")
                    .coldSchema("ARC_COLD").coldTable("实体_状态_历史")
                    .archiveTimeColumn("开始时间")
                    .retentionDays(90).cutoffTs(CUTOFF)
                    .pkColumn("编码").pkType(ArchiveTask.PkType.NUMERIC)
                    .columns(columns)
                    .chunkSize(20000)
                    .verifyMode(ArchiveTask.VerifyMode.SET_DIFF)
                    .deleteEnabled(true)
                    .build();

            ArchiveChunk chunk = ArchiveChunk.builder()
                    .taskId("probe").chunkId("c1").shardNo(1)
                    .timeLo(TIME_LO).timeHi(TIME_HI)
                    .build();

            ChunkExecutor executor = new ChunkExecutor(dialect);
            String hotWhere = executor.buildHotWhere(task, chunk);

            // 旧实现：冷侧只按批次过滤
            String coldWhereOld = "`ARCHIVE_BATCH_ID` = ?";
            // 新实现：冷侧按批次 + 与热侧一致的时间窗
            String coldWhereNew = executor.buildColdWhere(task, chunk, BATCH);

            System.out.println();
            System.out.println("热侧条件: " + hotWhere);
            System.out.println("旧冷侧条件: " + coldWhereOld);
            System.out.println("新冷侧条件: " + coldWhereNew);

            // 热侧参数：时间窗下界、上界、水位线
            List<Object> whereParams = new ArrayList<>(List.of(TIME_LO, TIME_HI, CUTOFF));
            // 冷侧参数：时间窗下界、上界、批次 ID
            List<Object> coldParamsNew = new ArrayList<>(List.of(TIME_LO, TIME_HI, BATCH));
            List<Object> coldParamsOld = new ArrayList<>(List.of(BATCH));

            System.out.println();
            System.out.println("=== 新实现（修复后）：批次 + 时间窗 ===");
            long newDiff = runDiff(dialect, conn, meta, task, columns, hotWhere, coldWhereNew,
                    whereParams, coldParamsNew);
            System.out.println("   差异合计 = " + newDiff);

            System.out.println();
            System.out.println("=== 旧实现（修复前）：仅批次 ===");
            long oldDiff = runDiff(dialect, conn, meta, task, columns, hotWhere, coldWhereOld,
                    whereParams, coldParamsOld);
            System.out.println("   差异合计 = " + oldDiff
                    + "（= 分片 000000 已归档并删除的 12 行，正是你看到的误报）");

            System.out.println();
            System.out.println("注：此时分片 000001 尚未复制，新实现的差异应为热侧行数"
                    + "（冷表还没有这批数据）；复制完成后冷热两侧对齐，差异才会归零。");
        }
    }

    /** 执行双向差集并返回差异合计。 */
    private static long runDiff(MySqlDialect dialect, Connection conn, TableMeta meta,
                                ArchiveTask task, List<String> columns,
                                String hotWhere, String coldWhere,
                                List<Object> whereParams, List<Object> coldParams) throws Exception {
        List<DbDialect.SqlStatement> stmts = dialect.buildVerifySetDiffSqls(meta,
                task.coldSchema(), task.coldTable(), columns, hotWhere, coldWhere);
        long total = 0;
        for (int i = 0; i < stmts.size(); i++) {
            DbDialect.SqlStatement st = stmts.get(i);
            int placeholders = count(st.sql());
            int expected = st.plan().groups().size()
                    * (st.plan().groups().get(0) == DbDialect.ParamGroup.COLD_WHERE
                        ? coldParams.size() : whereParams.size());
            System.out.println("   第" + (i + 1) + "条 占位符=" + placeholders + "，参数计划=" + st.plan().groups()
                    + "，实际参数=" + expected + (placeholders == expected ? " ✓" : " ✗ 不匹配"));

            try (PreparedStatement ps = conn.prepareStatement(st.sql())) {
                int idx = 1;
                for (DbDialect.ParamGroup g : st.plan().groups()) {
                    List<Object> src = (g == DbDialect.ParamGroup.COLD_WHERE) ? coldParams : whereParams;
                    for (Object o : src) {
                        if (o instanceof LocalDateTime ldt) {
                            dialect.setTimeParam(ps, idx++, ldt);
                        } else {
                            ps.setObject(idx++, o);
                        }
                    }
                }
                try (ResultSet rs = ps.executeQuery()) {
                    long v = rs.next() ? rs.getLong(1) : 0;
                    System.out.println("      → " + v);
                    total += v;
                }
            }
        }
        return total;
    }

    private static int count(String sql) {
        int n = 0;
        for (int i = 0; i < sql.length(); i++) {
            if (sql.charAt(i) == '?') n++;
        }
        return n;
    }
}
