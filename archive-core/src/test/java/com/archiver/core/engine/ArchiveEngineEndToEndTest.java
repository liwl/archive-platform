package com.archiver.core.engine;

import com.archiver.core.dialect.SqliteDialect;
import com.archiver.core.model.ArchiveChunk;
import com.archiver.core.model.ArchiveTask;
import com.archiver.core.model.DataSourceConfig;
import com.archiver.core.spi.TableMeta;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 端到端测试：用 SQLite 作为真实 JDBC 目标库，跑通 copy → verify → delete 全链路。
 *
 * <p>SQLite 通过 {@code ATTACH DATABASE} 模拟"同实例独立 schema"，
 * 与生产模型一致：热表在 main，冷表在附加库。
 */
class ArchiveEngineEndToEndTest {

    @TempDir
    Path tempDir;

    private Path hotDb;
    private Path coldDb;
    private Connection conn;

    @BeforeEach
    void setUp() throws Exception {
        hotDb = tempDir.resolve("hot.db");
        coldDb = tempDir.resolve("cold.db");
        Files.deleteIfExists(hotDb);
        Files.deleteIfExists(coldDb);

        conn = DriverManager.getConnection("jdbc:sqlite:" + hotDb);
        conn.setAutoCommit(true);

        try (java.sql.Statement st = conn.createStatement()) {
            st.execute("ATTACH DATABASE '" + coldDb.toString().replace("'", "''") + "' AS arc_cold");
            // SQLite 主库表不带 main. 前缀（main 为保留字）
            st.execute("""
                    CREATE TABLE t_order (
                        order_id   INTEGER PRIMARY KEY,
                        user_id    INTEGER NOT NULL,
                        order_amt  REAL,
                        status     TEXT,
                        created_at TEXT NOT NULL
                    )""");
            st.execute("CREATE INDEX idx_order_created ON t_order(created_at)");

            // 造数据：99 条老数据（应归档）+ 21 条新数据（应保留）
            //
            // 注意 order_id=7 被刻意造成「在主键分片区间内、但时间上不满足归档条件」的新数据。
            // 这是校验失败场景（T-03）的前提：只有当主键区间内存在一行被时间条件排除时，
            // 冷表里才会出现「有、热表里没有」的行，从而产生真实的双向差集。
            for (int i = 1; i <= 120; i++) {
                boolean old = i <= 100 && i != 7;
                String created = old
                        ? LocalDateTime.now().minusDays(200).toString()
                        : LocalDateTime.now().minusDays(5).toString();
                st.execute("INSERT INTO t_order VALUES (" + i + ", " + (i % 7) + ", "
                        + (i * 1.5) + ", 'DONE', '" + created + "')");
            }
        }
    }

    @AfterEach
    void tearDown() throws SQLException {
        // 必须显式关闭连接：Windows 上 SQLite 文件被连接持有时无法删除，
        // 会导致 @TempDir 清理失败
        if (conn != null && !conn.isClosed()) {
            conn.close();
        }
    }

    private DataSourceConfig dataSource() {
        return DataSourceConfig.builder()
                .id("test")
                .name("测试")
                .dbType("sqlite")
                .jdbcUrl("jdbc:sqlite:" + hotDb)
                .bizSchema("main")
                .coldSchema("arc_cold")
                .build();
    }

    private ArchiveTask task(ArchiveTask.VerifyMode mode, boolean deleteEnabled) {
        return ArchiveTask.builder()
                .taskId("t1")
                .name("订单归档")
                .datasourceId("test")
                .hotSchema("main")
                .hotTable("t_order")
                .coldSchema("arc_cold")
                .coldTable("t_order")
                .archiveTimeColumn("created_at")
                .retentionDays(90)
                .cutoffTs(LocalDateTime.now().minusDays(90))
                .pkColumn("order_id")
                .pkType(ArchiveTask.PkType.NUMERIC)
                .columns(List.of("order_id", "user_id", "order_amt", "status", "created_at"))
                .chunkSize(25)
                .verifyMode(mode)
                .deleteEnabled(deleteEnabled)
                .build();
    }

    private long countRows(String schemaTable) throws SQLException {
        try (java.sql.Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + schemaTable)) {
            return rs.next() ? rs.getLong(1) : -1;
        }
    }

    /** 模拟引擎的 ensureColdTable：创建冷表。 */
    private void createColdTable(SqliteDialect dialect, TableMeta meta, String coldTable)
            throws SQLException {
        try (java.sql.Statement st = conn.createStatement()) {
            st.execute(dialect.buildCreateColdTableSql(meta, "arc_cold", coldTable,
                    dialect.extraColumnDefinitions()));
        }
    }

    @Test
    @DisplayName("T-01 正常归档：老数据搬到冷表并从热表删除，新数据保留")
    void normalArchive() throws Exception {
        SqliteDialect dialect = new SqliteDialect();
        TableMeta meta = dialect.inspect(conn, "main", "t_order");
        assertEquals(5, meta.businessColumns().size());
        assertEquals("order_id", meta.singlePrimaryKey());
        
        createColdTable(dialect, meta, "t_order");

        ArchiveTask t = task(ArchiveTask.VerifyMode.SET_DIFF, true);
        ChunkPlanner planner = new ChunkPlanner();
        ChunkPlanner.Plan plan = planner.plan(conn, dialect, meta, t);
        assertTrue(plan.items().size() > 0, "应生成至少一个分片");

        ChunkExecutor executor = new ChunkExecutor(dialect);
        int shardNo = 0;
        for (ChunkPlanner.PlanItem item : plan.items()) {
            ArchiveChunk chunk = ArchiveChunk.builder()
                    .taskId("t1")
                    .chunkId("c" + shardNo++)
                    .shardNo(shardNo)
                    .rangeLo(item.pkLo() == null ? null : String.valueOf(item.pkLo()))
                    .rangeHi(item.pkHi() == null ? null : String.valueOf(item.pkHi()))
                    .timeLo(item.timeLo())
                    .timeHi(item.timeHi())
                    .build();

            conn.setAutoCommit(false);
            try {
                ChunkExecutor.Result r = executor.execute(conn, meta, t, chunk, "batch-1");
                assertTrue(r.verified(), "分片校验应通过");
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }

        assertEquals(99, countRows("arc_cold.t_order"), "冷表应有 99 条老数据");
        assertEquals(21, countRows("main.t_order"), "热表应剩 21 条新数据");
    }

    @Test
    @DisplayName("T-08 冷库是独立物理文件：连接关闭后归档数据仍在")
    void coldDatabaseIsPhysicalFile() throws Exception {
        // SQLite 没有真正的 schema，冷端靠 ATTACH 实现。
        // 冷库必须是真实文件，否则连接一关闭归档数据即全部丢失。
        SqliteDialect dialect = new SqliteDialect();
        java.nio.file.Path coldFile = tempDir.resolve("hot.cold.db");

        // 用独立连接，避免与 setUp 中已挂载的 arc_cold 冲突
        try (Connection c2 = DriverManager.getConnection("jdbc:sqlite:" + hotDb);
             java.sql.Statement st = c2.createStatement()) {
            st.execute(dialect.buildCreateSchemaSql(c2, "arc_cold2"));
            st.execute("CREATE TABLE IF NOT EXISTS arc_cold2.t_probe (id INTEGER PRIMARY KEY, v TEXT)");
            st.execute("INSERT INTO arc_cold2.t_probe VALUES (1, 'keep-me')");
        }
        assertTrue(java.nio.file.Files.exists(coldFile), "冷库应是热库同目录下的独立文件: " + coldFile);

        // 重新连接：冷端数据必须仍在
        try (Connection c3 = DriverManager.getConnection("jdbc:sqlite:" + hotDb);
             java.sql.Statement st = c3.createStatement()) {
            st.execute(dialect.buildCreateSchemaSql(c3, "arc_cold2"));
            try (ResultSet rs = st.executeQuery("SELECT v FROM arc_cold2.t_probe WHERE id=1")) {
                assertTrue(rs.next());
                assertEquals("keep-me", rs.getString(1));
            }
        }
    }

    @Test
    @DisplayName("T-09 校验失败时热表数据不被删除")
    void verificationFailureKeepsHotData() throws Exception {
        SqliteDialect dialect = new SqliteDialect();
        TableMeta meta = dialect.inspect(conn, "main", "t_order");
        createColdTable(dialect, meta, "t_order");
        ArchiveTask t = task(ArchiveTask.VerifyMode.SET_DIFF, true);

        // 制造污染：冷表里预置一条属于当前批次、且落在分片时间窗内的行（order_id=7），
        // 但热表侧的 order_id=7 时间是 5 天前（被时间条件排除），复制语句不会覆盖它。
        // 于是同一范围内冷侧比热侧多一行 → 双向差集非零 → 校验失败。
        //
        // 注意：污染行的时间必须落在分片窗口内。冷侧现在与热侧按同一时间窗圈定范围，
        // 窗口外的冷行本就不属于本分片，不该被算成差异（那是另一个分片的数据）。
        try (java.sql.Statement st = conn.createStatement()) {
            st.execute("INSERT INTO arc_cold.t_order (order_id, user_id, order_amt, status, created_at,"
                    + " ARCHIVE_BATCH_ID, ARCHIVED_AT) VALUES (7, 0, 10.5, 'DONE', '"
                    + LocalDateTime.now().minusDays(200) + "', 'batch-1', '"
                    + LocalDateTime.now() + "')");
        }

        ChunkPlanner planner = new ChunkPlanner();
        ChunkPlanner.Plan plan = planner.plan(conn, dialect, meta, t);
        ChunkExecutor executor = new ChunkExecutor(dialect);
        ChunkPlanner.PlanItem item = plan.items().get(0);
        ArchiveChunk chunk = ArchiveChunk.builder()
                .taskId("t1").chunkId("c0").shardNo(0)
                .rangeLo(item.pkLo() == null ? null : String.valueOf(item.pkLo()))
                .rangeHi(item.pkHi() == null ? null : String.valueOf(item.pkHi()))
                .timeLo(item.timeLo()).timeHi(item.timeHi())
                .build();

        conn.setAutoCommit(false);
        ChunkExecutor.VerificationFailedException ex = assertThrows(
                ChunkExecutor.VerificationFailedException.class,
                () -> executor.execute(conn, meta, t, chunk, "batch-1"));
        conn.rollback();
        conn.setAutoCommit(true);

        assertTrue(ex.getMessage().contains("热表数据未删除"));
        assertEquals(120, countRows("main.t_order"), "校验失败后热表数据必须完整保留");
    }

    @Test
    @DisplayName("T-04 重复归档幂等：冷表行数不增长")
    void idempotentRepeat() throws Exception {
        SqliteDialect dialect = new SqliteDialect();
        TableMeta meta = dialect.inspect(conn, "main", "t_order");
        createColdTable(dialect, meta, "t_order");
        ArchiveTask t = task(ArchiveTask.VerifyMode.SET_DIFF, true);
        ChunkPlanner planner = new ChunkPlanner();
        ChunkPlanner.Plan plan = planner.plan(conn, dialect, meta, t);
        ChunkExecutor executor = new ChunkExecutor(dialect);

        // 第一轮
        runAll(executor, meta, t, plan, "batch-1");
        assertEquals(99, countRows("arc_cold.t_order"));

        // 第二轮：热表已无老数据，重复执行不应让冷表行数增长
        runAll(executor, meta, t, plan, "batch-2");
        assertEquals(99, countRows("arc_cold.t_order"), "重复归档后冷表行数不应增长");
    }

    @Test
    @DisplayName("仅复制模式：不删除热表")
    void copyOnlyMode() throws Exception {
        SqliteDialect dialect = new SqliteDialect();
        TableMeta meta = dialect.inspect(conn, "main", "t_order");
        createColdTable(dialect, meta, "t_order");
        ArchiveTask t = task(ArchiveTask.VerifyMode.SET_DIFF, false);
        ChunkPlanner planner = new ChunkPlanner();
        ChunkPlanner.Plan plan = planner.plan(conn, dialect, meta, t);
        ChunkExecutor executor = new ChunkExecutor(dialect);

        runAll(executor, meta, t, plan, "batch-1");
        assertEquals(99, countRows("arc_cold.t_order"), "冷表应有 99 条");
        assertEquals(120, countRows("main.t_order"), "仅复制模式下热表应保持不变");
    }

    @Test
    @DisplayName("COUNT 校验模式可用")
    void countVerifyMode() throws Exception {
        SqliteDialect dialect = new SqliteDialect();
        TableMeta meta = dialect.inspect(conn, "main", "t_order");
        createColdTable(dialect, meta, "t_order");
        ArchiveTask t = task(ArchiveTask.VerifyMode.COUNT, true);
        ChunkPlanner planner = new ChunkPlanner();
        ChunkPlanner.Plan plan = planner.plan(conn, dialect, meta, t);
        ChunkExecutor executor = new ChunkExecutor(dialect);
        runAll(executor, meta, t, plan, "batch-1");
        assertEquals(99, countRows("arc_cold.t_order"));
        assertEquals(21, countRows("main.t_order"));
    }

    @Test
    @DisplayName("SAMPLE 校验模式可用")
    void sampleVerifyMode() throws Exception {
        SqliteDialect dialect = new SqliteDialect();
        TableMeta meta = dialect.inspect(conn, "main", "t_order");
        createColdTable(dialect, meta, "t_order");
        ArchiveTask t = task(ArchiveTask.VerifyMode.SAMPLE, true);
        ChunkPlanner planner = new ChunkPlanner();
        ChunkPlanner.Plan plan = planner.plan(conn, dialect, meta, t);
        ChunkExecutor executor = new ChunkExecutor(dialect);
        runAll(executor, meta, t, plan, "batch-1");
        assertEquals(99, countRows("arc_cold.t_order"));
        assertEquals(21, countRows("main.t_order"));
    }

    @Test
    @DisplayName("删除语句幂等：重复执行不会误删新数据")
    void deleteIsIdempotent() throws Exception {
        SqliteDialect dialect = new SqliteDialect();
        TableMeta meta = dialect.inspect(conn, "main", "t_order");
        createColdTable(dialect, meta, "t_order");
        ArchiveTask t = task(ArchiveTask.VerifyMode.SET_DIFF, true);
        ChunkPlanner planner = new ChunkPlanner();
        ChunkPlanner.Plan plan = planner.plan(conn, dialect, meta, t);
        ChunkExecutor executor = new ChunkExecutor(dialect);

        runAll(executor, meta, t, plan, "batch-1");
        assertEquals(21, countRows("main.t_order"));

        // 再执行一次删除（模拟重复），新数据不能被删
        String hotWhere = executor.buildHotWhere(t, ArchiveChunk.builder()
                .taskId("t1").chunkId("c0").shardNo(0)
                .rangeLo("1").rangeHi("100").build());
        try (var ps = conn.prepareStatement(dialect.buildDeleteSql(meta, hotWhere))) {
            ps.setLong(1, 1);
            ps.setLong(2, 100);
            dialect.setTimeParam(ps, 3, LocalDateTime.now().minusDays(90));
            ps.executeUpdate();
        }
        assertEquals(21, countRows("main.t_order"), "新数据不能被误删");
    }

    @Test
    @DisplayName("T-10 字符类型归档时间列必须告警：静默搬 0 行的高发点")
    void stringTimeColumnRaisesWarning() {
        SqliteDialect dialect = new SqliteDialect();
        TableMeta meta = dialect.inspect(conn, "main", "t_order");

        // 任务把归档时间列指向一个不存在的列
        ArchiveTask bad = task(ArchiveTask.VerifyMode.SET_DIFF, true).toBuilder()
                .archiveTimeColumn("no_such_col")
                .build();
        ChunkPlanner planner = new ChunkPlanner();
        ChunkPlanner.Plan plan = planner.plan(conn, dialect, meta, bad);
        assertTrue(plan.warning() != null && plan.warning().contains("不存在"),
                "不存在的归档时间列必须告警: " + plan.warning());
    }

    @Test
    @DisplayName("T-11 字符类型归档时间列的告警不被「无满足归档条件的行」覆盖")
    void stringTypeWarningNotOverwritten() throws Exception {
        SqliteDialect dialect = new SqliteDialect();
        TableMeta meta = dialect.inspect(conn, "main", "t_order");

        // 构造一张「时间存成文本」的表：文本时间列与水位线比较走字典序
        try (java.sql.Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t_strtime (id INTEGER PRIMARY KEY, ts TEXT NOT NULL)");
            st.execute("INSERT INTO t_strtime VALUES (1, '2020-01-01T00:00:00')");
        }
        TableMeta strMeta = dialect.inspect(conn, "main", "t_strtime");
        ArchiveTask t = ArchiveTask.builder()
                .taskId("t1").name("字符串时间列")
                .datasourceId("test")
                .hotSchema("main").hotTable("t_strtime")
                .coldSchema("arc_cold").coldTable("t_strtime")
                .archiveTimeColumn("ts")
                .retentionDays(90)
                .cutoffTs(LocalDateTime.now().minusDays(90))
                .pkColumn("id").pkType(ArchiveTask.PkType.NUMERIC)
                .columns(List.of("id", "ts"))
                .chunkSize(100)
                .verifyMode(ArchiveTask.VerifyMode.SET_DIFF)
                .deleteEnabled(true)
                .build();

        ChunkPlanner.Plan plan = new ChunkPlanner().plan(conn, dialect, strMeta, t);
        assertTrue(plan.warning() != null, "字符类型时间列必须产生告警");
        assertTrue(plan.warning().contains("字符类型"),
                "告警必须说明是字符类型问题: " + plan.warning());
        assertTrue(plan.warning().contains("字典序"),
                "告警必须说明比较语义已退化: " + plan.warning());
    }

    /**
     * T-12 按时间窗分片：多片连续执行，每片校验都必须通过。
     *
     * <p><b>这是「冷侧范围必须与热侧一致」这条规则的回归防线。</b>
     *
     * <p>历史缺陷：同一批次内所有分片共用一个批次 ID，而每个分片在
     * copy→verify→delete 后都会把热表对应行删掉。校验第 N 个分片时，
     * 冷侧若只按批次 ID 过滤（本就是缺陷实现），就会把本批次<b>前面分片
     * 已删除的行</b>也算进冷侧 —— 这些行在热侧窗口里不存在 →
     * 冷−热 = 前面分片搬走的行数 → <b>从第二个分片起必然报「校验失败」</b>。
     *
     * <p>该缺陷只在按时间窗分片时暴露：PK_RANGE 模式下主键区间本身就是
     * 范围界定，冷侧的主键区间已把其它分片的行排除。而早期 SQLite 方言
     * 不读取普通索引 → 本地端到端测试全部落在 PK_RANGE 模式，
     * 这条路径从未被覆盖过。
     */
    @Test
    @DisplayName("T-12 时间窗分片多片连续执行：每片校验都通过，不误报差异")
    void timeShardMultiChunkVerification() throws Exception {
        SqliteDialect dialect = new SqliteDialect();

        // 造一张时间列有索引的表，数据分布在 3 个 30 天窗口里
        try (java.sql.Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE t_hist (
                        id     INTEGER PRIMARY KEY,
                        amt    REAL,
                        memo   TEXT,
                        ts     TEXT NOT NULL
                    )""");
            st.execute("CREATE INDEX idx_hist_ts ON t_hist(ts)");
            // 三个窗口，每个窗口 4 行；窗口跨度 30 天，分片窗口也是 30 天
            int id = 1;
            for (int w = 0; w < 3; w++) {
                String ts = LocalDateTime.now().minusDays(200 - w * 30L).toString();
                for (int i = 0; i < 4; i++) {
                    st.execute("INSERT INTO t_hist VALUES (" + (id++) + ", " + (id * 1.5)
                            + ", 'row-" + id + "', '" + ts + "')");
                }
            }
            // 一行新数据：必须留在热表
            st.execute("INSERT INTO t_hist VALUES (999, 1.0, 'new', '"
                    + LocalDateTime.now().minusDays(5) + "')");
        }

        TableMeta meta = dialect.inspect(conn, "main", "t_hist");
        assertTrue(meta.hasIndexLeading("ts"), "SQLite 方言必须能探测到普通索引，否则时间分片路径无从测试");
        createColdTable(dialect, meta, "t_hist");

        ArchiveTask t = ArchiveTask.builder()
                .taskId("t2").name("历史归档")
                .datasourceId("test")
                .hotSchema("main").hotTable("t_hist")
                .coldSchema("arc_cold").coldTable("t_hist")
                .archiveTimeColumn("ts")
                .retentionDays(90)
                .cutoffTs(LocalDateTime.now().minusDays(90))
                .pkColumn("id").pkType(ArchiveTask.PkType.NUMERIC)
                .columns(List.of("id", "amt", "memo", "ts"))
                .chunkSize(25)
                .verifyMode(ArchiveTask.VerifyMode.SET_DIFF)
                .deleteEnabled(true)
                .build();

        ChunkPlanner planner = new ChunkPlanner();
        ChunkPlanner.Plan plan = planner.plan(conn, dialect, meta, t);
        assertEquals(ArchiveTask.ShardKeyType.TIME, plan.shardKeyType(),
                "时间列有索引时应按时间窗分片");
        assertTrue(plan.items().size() >= 3, "应生成多个分片: " + plan.items().size());

        // 逐片执行：任何一片校验失败都必须让测试失败
        int shardNo = 0;
        for (ChunkPlanner.PlanItem item : plan.items()) {
            ArchiveChunk chunk = ArchiveChunk.builder()
                    .taskId("t2").chunkId("c" + shardNo).shardNo(shardNo++)
                    .rangeLo(item.pkLo() == null ? null : String.valueOf(item.pkLo()))
                    .rangeHi(item.pkHi() == null ? null : String.valueOf(item.pkHi()))
                    .timeLo(item.timeLo()).timeHi(item.timeHi())
                    .build();
            conn.setAutoCommit(false);
            try {
                ChunkExecutor.Result r = new ChunkExecutor(dialect)
                        .execute(conn, meta, t, chunk, "batch-T");
                assertTrue(r.verified(), "分片 " + chunk.chunkId() + " 校验应通过");
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }

        assertEquals(12, countRows("arc_cold.t_hist"), "12 行老数据应全部进冷表");
        assertEquals(1, countRows("main.t_hist"), "热表应只剩 1 行新数据");
    }

    /**
     * T-13 同一批次的第二个分片不得把前面分片已删除的行算成差异。
     *
     * <p>直接锁定冷侧条件：它必须包含与热侧一致的时间窗，
     * 否则冷侧范围会退化成「整个批次」。
     */
    @Test
    @DisplayName("T-13 冷侧校验条件必须含与热侧一致的时间窗")
    void coldWhereKeepsTimeWindow() {
        SqliteDialect dialect = new SqliteDialect();
        ArchiveTask t = task(ArchiveTask.VerifyMode.SET_DIFF, true);
        ArchiveChunk chunk = ArchiveChunk.builder()
                .taskId("t1").chunkId("c1").shardNo(1)
                .timeLo(LocalDateTime.now().minusDays(200))
                .timeHi(LocalDateTime.now().minusDays(170))
                .build();

        String coldWhere = new ChunkExecutor(dialect).buildColdWhere(t, chunk, "batch-1");
        assertTrue(coldWhere.contains("created_at"), "冷侧必须按归档时间列圈定范围: " + coldWhere);
        assertTrue(coldWhere.contains(">=") && coldWhere.contains("<"),
                "冷侧必须包含时间窗的上下界: " + coldWhere);
        assertTrue(coldWhere.contains("ARCHIVE_BATCH_ID"), "冷侧仍需限定批次: " + coldWhere);
    }

    @Test
    @DisplayName("T-13 崩溃续跑：已提交分片重复执行应幂等跳过，不被误判为校验失败")
    void repeatedExecutionAfterCommitIsIdempotent() throws Exception {
        SqliteDialect dialect = new SqliteDialect();
        TableMeta meta = dialect.inspect(conn, "main", "t_order");
        createColdTable(dialect, meta, "t_order");

        ArchiveTask t = task(ArchiveTask.VerifyMode.SET_DIFF, true);
        ChunkPlanner.PlanItem item = new ChunkPlanner().plan(conn, dialect, meta, t).items().get(0);
        ArchiveChunk chunk = ArchiveChunk.builder()
                .taskId("t1").chunkId("c0").shardNo(0)
                .rangeLo(item.pkLo() == null ? null : String.valueOf(item.pkLo()))
                .rangeHi(item.pkHi() == null ? null : String.valueOf(item.pkHi()))
                .timeLo(item.timeLo()).timeHi(item.timeHi())
                .build();
        ChunkExecutor executor = new ChunkExecutor(dialect);

        // 第一次：正常提交。模拟引擎在 commit 之后、写 DONE 之前崩溃。
        conn.setAutoCommit(false);
        try {
            executor.execute(conn, meta, t, chunk, "batch-crash");
            conn.commit();
        } finally {
            conn.setAutoCommit(true);
        }

        // 第二次：任务被重置为 PENDING 后重跑同一分片。热侧已空、冷侧同批次有行，
        // 修复前会因差集非零抛 VerificationFailedException，修复后应直接跳过。
        ChunkExecutor.Result again = executor.execute(conn, meta, t, chunk, "batch-crash");
        assertTrue(again.verified(), "已归档分片重跑应视为成功");
        assertEquals(0, again.movedRows(), "重跑不应重复搬移");
        assertEquals(0, again.deletedRows(), "重跑不应重复删除");
        assertTrue(again.detail().contains("已归档"), "应明确记录为崩溃恢复跳过");
    }

    @Test
    @DisplayName("P-01 字符主键按元数据绑定，不被任务里误配的 NUMERIC 带偏")
    void varcharPkBindsAsStringDespiteNumericTaskType() {
        TableMeta varcharMeta = new TableMeta("main", "t_code", List.of(
                        new TableMeta.ColumnMeta("code", java.sql.Types.VARCHAR, "VARCHAR", 32, 0, false, false)),
                List.of("code"), List.of(), false);
        TableMeta numericMeta = new TableMeta("main", "t_order", List.of(
                        new TableMeta.ColumnMeta("order_id", java.sql.Types.BIGINT, "BIGINT", 19, 0, false, false)),
                List.of("order_id"), List.of(), false);
        ArchiveTask t = task(ArchiveTask.VerifyMode.COUNT, true).toBuilder()
                .pkColumn("code")
                .pkType(ArchiveTask.PkType.NUMERIC)
                .build();
        ChunkExecutor executor = new ChunkExecutor(new SqliteDialect());

        assertEquals("2279640518945144832", executor.convertPk(varcharMeta, t, "2279640518945144832"),
                "VARCHAR 主键必须绑定字符串，否则达梦报「无法比较的数据类型」");
        ArchiveTask numericTask = t.toBuilder().pkColumn("order_id").build();
        assertEquals(7L, executor.convertPk(numericMeta, numericTask, "7"),
                "真正的数值主键仍需转为 Long 绑定");
    }

    private void runAll(ChunkExecutor executor, TableMeta meta, ArchiveTask t,
                        ChunkPlanner.Plan plan, String batchId) throws SQLException {
        int shardNo = 0;
        for (ChunkPlanner.PlanItem item : plan.items()) {
            ArchiveChunk chunk = ArchiveChunk.builder()
                    .taskId("t1").chunkId("c" + shardNo).shardNo(shardNo++)
                    .rangeLo(item.pkLo() == null ? null : String.valueOf(item.pkLo()))
                    .rangeHi(item.pkHi() == null ? null : String.valueOf(item.pkHi()))
                    .timeLo(item.timeLo()).timeHi(item.timeHi())
                    .build();
            conn.setAutoCommit(false);
            try {
                executor.execute(conn, meta, t, chunk, batchId);
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }
}
