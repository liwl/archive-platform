package com.archiver.storage.sqlite;

import com.archiver.core.engine.ArchiveEngine;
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
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 引擎级测试：{@link ArchiveEngine#run} 在真实 JDBC 目标库上的完整行为。
 *
 * <p>本类固化一个在真机 MySQL 上暴露过的缺陷：
 * 当<b>没有任何行超过保留期</b>时，分片规划结果为空，
 * 引擎取 {@code chunks.get(0)} 派生命批次号会抛
 * {@code IndexOutOfBoundsException}，任务被误判为「执行异常」而标记 FAILED。
 * 正确行为是：正常结束，标记 SUCCESS，并明确说明无满足归档条件的行。
 */
class ArchiveEngineRunTest {

    @TempDir
    Path tempDir;

    private SqliteArchiveStore store;
    private Path hotDb;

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

    /** 建一张只有「近期数据」的业务表：全部在保留期内，没有任何行可归档。 */
    private void createRecentOnlyTable() throws Exception {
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
            for (int i = 1; i <= 10; i++) {
                String created = LocalDateTime.now().minusDays(3).toString();
                st.execute("INSERT INTO t_event VALUES (" + i + ", 'e" + i + "', "
                        + (i * 1.5) + ", '近期数据', '" + created + "')");
            }
        }
    }

    private ArchiveTask task() {
        return ArchiveTask.builder()
                .taskId("task-empty").name("空归档").datasourceId("ds-1")
                .hotSchema("main").hotTable("t_event")
                .coldSchema("arc_cold").coldTable("t_event")
                .archiveTimeColumn("created_at").retentionDays(90)
                .cutoffTs(LocalDateTime.now().minusDays(90))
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

    @Test
    @DisplayName("E-01 无行超过保留期：任务正常成功，不抛 IndexOutOfBounds")
    void noArchivableRowsEndsSuccessfully() throws Exception {
        createRecentOnlyTable();
        ArchiveTask t = task();
        store.saveTask(t);

        ArchiveEngine engine = new ArchiveEngine(store);
        ArchiveEngine.RunResult r = engine.run(t, dataSource());

        assertTrue(r.success(), "没有可归档数据时任务应当成功结束，而不是失败");
        assertEquals(0, r.movedRows(), "不应搬移任何行");
        assertEquals(0, r.deletedRows(), "不应删除任何行");
        assertEquals("无满足归档条件的行", r.message());

        ArchiveTask after = store.findTask("task-empty").orElseThrow();
        assertEquals(ArchiveTask.State.SUCCESS, after.state(),
                "任务状态应为 SUCCESS，而非 FAILED");
    }

    @Test
    @DisplayName("E-02 有行超过保留期：正常搬移并删除，分片全部完成")
    void archivesOldRows() throws Exception {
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
            // 前 6 行是 200 天前的老数据（应归档），后 4 行是近期数据（应保留）
            for (int i = 1; i <= 10; i++) {
                String created = (i <= 6)
                        ? LocalDateTime.now().minusDays(200).toString()
                        : LocalDateTime.now().minusDays(3).toString();
                st.execute("INSERT INTO t_event VALUES (" + i + ", 'e" + i + "', "
                        + (i * 1.5) + ", '" + (i <= 6 ? "老数据" : "近期数据") + "', '" + created + "')");
            }
        }
        ArchiveTask t = task();
        store.saveTask(t);

        ArchiveEngine engine = new ArchiveEngine(store);
        ArchiveEngine.RunResult r = engine.run(t, dataSource());

        assertTrue(r.success(), "归档应成功: " + r.message());
        assertEquals(6, r.movedRows(), "应搬移 6 行老数据");
        assertEquals(6, r.deletedRows(), "应删除 6 行热表数据");
        assertTrue(r.doneChunks() > 0, "应有完成的分片");

        ArchiveTask after = store.findTask("task-empty").orElseThrow();
        assertEquals(ArchiveTask.State.SUCCESS, after.state());
    }
}
