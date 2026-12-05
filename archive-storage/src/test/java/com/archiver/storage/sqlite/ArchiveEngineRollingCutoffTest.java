package com.archiver.storage.sqlite;

import com.archiver.core.engine.ArchiveEngine;
import com.archiver.core.model.ArchiveChunk;
import com.archiver.core.model.ArchiveTask;
import com.archiver.core.model.DataSourceConfig;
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
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 滚动水位线：{@code cutoff = 执行时刻 − 保留期}。
 *
 * <p>固化的是归档平台最核心的能力边界：
 * <ul>
 *   <li><b>第二次执行必须能归档「新变老」的数据</b>。若水位线在创建时一次性固化，
 *       cron 定时任务从第二次触发起就是空转，热表永远瘦不下来；</li>
 *   <li><b>有未完成分片时水位线绝不漂移</b>。分片范围已按旧水位线固化，
 *       中途改写会让「冷侧按分片圈定、热侧按水位线圈定」→ 双向差集必然非零。</li>
 * </ul>
 *
 * <p>为了让「时间推移」可确定性复现，引擎的当前时刻由测试注入（可控时钟）。
 * 否则只能用「等真实时间」来验证，测试既慢又不稳定。
 */
class ArchiveEngineRollingCutoffTest {

    @TempDir
    Path tempDir;

    /** 固定的基准时刻，避免测试结果随运行时刻漂移。 */
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 1, 15, 2, 0, 0);

    private SqliteArchiveStore store;
    private Path hotDb;
    /** 可控时钟：测试推进它来模拟「时间过去了」。 */
    private final AtomicReference<LocalDateTime> now = new AtomicReference<>(T0);

    @BeforeEach
    void setUp() throws Exception {
        hotDb = tempDir.resolve("biz.db");
        Files.deleteIfExists(hotDb);
        store = new SqliteArchiveStore(tempDir.resolve("meta.db"),
                "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=");
    }

    @AfterEach
    void tearDown() {
        if (store != null) store.close();
    }

    private ArchiveEngine engine() {
        return new ArchiveEngine(store, 3600_000, now::get);
    }

    /**
     * 造一张业务表：
     * <ul>
     *   <li>5 行「早该归档」的老数据（200 天前）；</li>
     *   <li>5 行「刚好变老」的数据（85 天前）—— 第一轮时还在保留期内，
     *       第二轮（时钟推进 10 天）时刚好越过水位线；</li>
     *   <li>5 行新鲜数据（5 天前）—— 任何一轮都不该被搬走。</li>
     * </ul>
     */
    private void createTable() throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + hotDb);
             Statement st = c.createStatement()) {
            st.execute("""
                    CREATE TABLE t_event (
                        id     INTEGER PRIMARY KEY,
                        name   TEXT,
                        amount REAL,
                        memo   TEXT,
                        created_at TEXT NOT NULL
                    )""");
            int id = 1;
            for (int i = 0; i < 5; i++) {
                insert(st, id++, T0.minusDays(200));
            }
            for (int i = 0; i < 5; i++) {
                insert(st, id++, T0.minusDays(85));
            }
            for (int i = 0; i < 5; i++) {
                insert(st, id++, T0.minusDays(5));
            }
        }
    }

    private void insert(Statement st, int id, LocalDateTime createdAt) throws Exception {
        st.execute("INSERT INTO t_event VALUES (" + id + ", 'e" + id + "', "
                + (id * 1.5) + ", 'memo', '" + createdAt + "')");
    }

    private ArchiveTask task() {
        return ArchiveTask.builder()
                .taskId("task-roll").name("滚动水位线").datasourceId("ds-1")
                .hotSchema("main").hotTable("t_event")
                .coldSchema("arc_cold").coldTable("t_event")
                .archiveTimeColumn("created_at").retentionDays(90)
                .cutoffTs(T0.minusDays(90))
                .pkColumn("id").pkType(ArchiveTask.PkType.NUMERIC)
                .columns(List.of("id", "name", "amount", "memo", "created_at"))
                .chunkSize(100)
                .verifyMode(ArchiveTask.VerifyMode.SET_DIFF)
                .deleteEnabled(true)
                .enabled(true)
                .state(ArchiveTask.State.PENDING)
                .createdAt(Instant.now()).updatedAt(Instant.now())
                .build();
    }

    private DataSourceConfig dataSource() {
        return DataSourceConfig.builder()
                .id("ds-1").name("测试").dbType("sqlite")
                .jdbcUrl("jdbc:sqlite:" + hotDb)
                .bizSchema("main").coldSchema("arc_cold")
                .build();
    }

    private long hotCount() throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + hotDb);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t_event")) {
            return rs.next() ? rs.getLong(1) : -1;
        }
    }

    private long coldCount() throws Exception {
        Path coldDb = tempDir.resolve("biz.cold.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + coldDb);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t_event")) {
            return rs.next() ? rs.getLong(1) : -1;
        }
    }

    @Test
    @DisplayName("R-01 第二次执行归档新变老的数据：水位线随执行时刻滚动")
    void secondRunArchivesNewlyAgedRows() throws Exception {
        createTable();
        store.saveTask(task());

        // 第一轮：只有 200 天前的老数据越过水位线
        ArchiveEngine.RunResult r1 = engine().run(store.findTask("task-roll").orElseThrow(),
                dataSource());
        assertTrue(r1.success(), "第一轮应成功：" + r1.message());
        assertEquals(5, r1.movedRows(), "第一轮只应搬走 200 天前的老数据");
        assertEquals(10, hotCount(), "热表应剩 10 行（85 天前 5 行 + 新鲜 5 行）");

        // 时钟推进 10 天 → 水位线从 T0-90 推进到 T0-80
        now.set(T0.plusDays(10));

        ArchiveEngine.RunResult r2 = engine().run(store.findTask("task-roll").orElseThrow(),
                dataSource());
        assertTrue(r2.success(), "第二轮应成功：" + r2.message());
        assertEquals(5, r2.movedRows(),
                "第二轮必须把「新变老」的 5 行搬走 —— 这正是滚动水位线的意义");
        assertEquals(5, hotCount(), "热表应只剩 5 行新鲜数据");
        assertEquals(10, coldCount(), "冷表应累计 10 行");

        // 归档任务的水位线应已推进
        ArchiveTask after = store.findTask("task-roll").orElseThrow();
        assertEquals(T0.plusDays(10).minusDays(90), after.cutoffTs(),
                "持久化的水位线应等于「本轮执行时刻 − 保留期」");
    }

    @Test
    @DisplayName("R-02 水位线不推进时，重复执行不搬走任何新数据")
    void repeatedRunWithoutTimeAdvanceIsIdempotent() throws Exception {
        createTable();
        store.saveTask(task());

        ArchiveEngine.RunResult r1 = engine().run(store.findTask("task-roll").orElseThrow(),
                dataSource());
        assertEquals(5, r1.movedRows());

        ArchiveEngine.RunResult r2 = engine().run(store.findTask("task-roll").orElseThrow(),
                dataSource());
        assertTrue(r2.success(), "第二轮应正常结束：" + r2.message());
        assertEquals(0, r2.movedRows(), "时间没推进，不应有新数据越过水位线");
        assertEquals(5, coldCount(), "冷表行数不应变化（第二轮无新增归档）");
        assertEquals(10, hotCount(), "热表行数不应变化");
    }

    @Test
    @DisplayName("R-03 有未完成分片时水位线不漂移，也不重新规划")
    void unfinishedChunksKeepCutoffAndPlan() throws Exception {
        createTable();
        ArchiveTask t = task();
        store.saveTask(t);

        // 造一个失败分片，模拟「上一轮跑到一半失败」
        store.saveChunks(List.of(ArchiveChunk.builder()
                .taskId("task-roll").chunkId("c0").shardNo(0)
                .state(ArchiveChunk.State.FAILED)
                .createdAt(Instant.now()).updatedAt(Instant.now()).build()));

        now.set(T0.plusDays(30));
        ArchiveEngine.RunResult r = engine().run(store.findTask("task-roll").orElseThrow(),
                dataSource());

        ArchiveTask after = store.findTask("task-roll").orElseThrow();
        assertEquals(T0.minusDays(90), after.cutoffTs(),
                "有未完成分片时水位线必须钉死在原值：分片范围已按它固化");
        List<ArchiveChunk> chunks = store.listChunks("task-roll");
        assertEquals(1, chunks.size(), "不得重新规划：既有的分片范围必须原样沿用");
        assertEquals("c0", chunks.get(0).chunkId());
        assertFalse(r.success(), "存在失败分片时任务不应报成功");
    }

    @Test
    @DisplayName("R-04 保留期改小时，水位线前移，归档范围随之扩大")
    void shorterRetentionWidensScope() throws Exception {
        createTable();
        store.saveTask(task());

        // 先用保留期 365 天执行：85 天前的数据也不够老，什么都搬不走
        ArchiveTask wide = store.findTask("task-roll").orElseThrow().toBuilder()
                .retentionDays(365).build();
        store.updateTask(wide);
        ArchiveEngine.RunResult r1 = engine().run(wide, dataSource());
        assertTrue(r1.success(), "第一轮应成功：" + r1.message());
        assertEquals(0, r1.movedRows(), "保留期 365 天时，200 天前的老数据也不够老");
        assertEquals(15, hotCount());

        // 保留期缩到 30 天 → 水位线大幅前移
        now.set(T0.plusDays(30));
        ArchiveTask narrow = store.findTask("task-roll").orElseThrow().toBuilder()
                .retentionDays(30).build();
        store.updateTask(narrow);
        ArchiveEngine.RunResult r2 = engine().run(narrow, dataSource());

        assertTrue(r2.success(), "第二轮应成功：" + r2.message());
        assertEquals(15, r2.movedRows(),
                "保留期 30 天时，200 天前与 85 天前的数据都该被搬走");
        assertNotEquals(T0.minusDays(90), store.findTask("task-roll").orElseThrow().cutoffTs(),
                "保留期变了，水位线必须跟着重算");
    }

    // ── TIME 时间窗分片路径 ────────────────────────────────────────────────

    /**
     * 造一张<b>时间列有索引</b>的表 → 规划器走 TIME 时间窗分片路径。
     *
     * <p>生产中大多数任务是这条路径（时间列有索引时规划器选 TIME 而非 PK_RANGE），
     * 而 TIME 模式下第二轮会<b>重新计算时间窗口</b>，与 PK_RANGE 的行为不同，
     * 必须单独覆盖。
     */
    private void createTimeIndexedTable() throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + hotDb);
             Statement st = c.createStatement()) {
            st.execute("""
                    CREATE TABLE t_event (
                        id     INTEGER PRIMARY KEY,
                        name   TEXT,
                        amount REAL,
                        memo   TEXT,
                        created_at TEXT NOT NULL
                    )""");
            // 时间索引 → 规划器走 TIME 模式
            st.execute("CREATE INDEX idx_event_created ON t_event(created_at)");
            int id = 1;
            for (int i = 0; i < 5; i++) {
                insert(st, id++, T0.minusDays(200));
            }
            for (int i = 0; i < 5; i++) {
                insert(st, id++, T0.minusDays(85));
            }
            for (int i = 0; i < 5; i++) {
                insert(st, id++, T0.minusDays(5));
            }
        }
    }

    @Test
    @DisplayName("R-05 TIME 时间窗分片：第二轮按新水位线重算窗口，归档新变老的数据")
    void timeShardModeSecondRunArchivesNewlyAgedRows() throws Exception {
        createTimeIndexedTable();
        store.saveTask(task());

        // 第一轮：只有 200 天前的老数据越过水位线
        ArchiveEngine.RunResult r1 = engine().run(store.findTask("task-roll").orElseThrow(),
                dataSource());
        assertTrue(r1.success(), "第一轮应成功：" + r1.message());
        assertEquals(5, r1.movedRows(), "第一轮只应搬走 200 天前的老数据");
        assertEquals(10, hotCount());

        // 时钟推进 10 天 → 水位线从 T0-90 推进到 T0-80
        now.set(T0.plusDays(10));

        ArchiveEngine.RunResult r2 = engine().run(store.findTask("task-roll").orElseThrow(),
                dataSource());
        assertTrue(r2.success(), "第二轮应成功：" + r2.message());
        assertEquals(5, r2.movedRows(),
                "TIME 模式下第二轮必须按新水位线重算时间窗，把「刚变老」的 5 行搬走");
        assertEquals(5, hotCount(), "热表应只剩 5 行新鲜数据");
        assertEquals(10, coldCount(), "冷表应累计 10 行");

        // 第二轮的分片必须是重新规划出来的，且全部完成
        List<ArchiveChunk> chunks = store.listChunks("task-roll");
        assertTrue(chunks.size() >= 1, "第二轮应重新生成分片记录");
        for (ArchiveChunk c : chunks) {
            assertEquals(ArchiveChunk.State.DONE, c.state(),
                    "第二轮分片应全部完成：分片 " + c.chunkId());
        }
    }

    @Test
    @DisplayName("R-06 TIME 模式：有未完成分片时沿用旧时间窗，不重新规划")
    void timeShardModeKeepsPlanWhenUnfinished() throws Exception {
        createTimeIndexedTable();
        store.saveTask(task());

        // 造一个失败分片：模拟上一轮时间窗分片跑到一半失败
        store.saveChunks(List.of(ArchiveChunk.builder()
                .taskId("task-roll").chunkId("c0").shardNo(0)
                .state(ArchiveChunk.State.FAILED)
                .createdAt(Instant.now()).updatedAt(Instant.now()).build()));

        now.set(T0.plusDays(30));
        engine().run(store.findTask("task-roll").orElseThrow(), dataSource());

        ArchiveTask after = store.findTask("task-roll").orElseThrow();
        assertEquals(T0.minusDays(90), after.cutoffTs(),
                "有未完成分片时水位线必须钉死，否则时间窗与已删行范围错位");
        assertEquals(1, store.listChunks("task-roll").size(),
                "不得重新规划：既有的时间窗分片范围必须原样沿用");
    }
}
