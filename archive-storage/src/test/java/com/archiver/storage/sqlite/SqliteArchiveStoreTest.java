package com.archiver.storage.sqlite;

import com.archiver.core.model.ArchiveChunk;
import com.archiver.core.model.ArchiveTask;
import com.archiver.core.model.DataSourceConfig;
import com.archiver.core.spi.ArchiveStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 存储层测试：建表、任务/分片/日志/审计读写、确认令牌。
 *
 * <p>这层此前没有测试覆盖，导致过两个严重缺陷漏网：
 * 建表脚本被整段跳过、时间戳写入与解析格式不一致。
 */
class SqliteArchiveStoreTest {

    @TempDir
    Path tempDir;

    private SqliteArchiveStore store;

    @BeforeEach
    void setUp() {
        store = new SqliteArchiveStore(tempDir.resolve("meta.db"),
                "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=");
    }

    @AfterEach
    void tearDown() {
        if (store != null) store.close();
    }

    private ArchiveTask sampleTask() {
        return ArchiveTask.builder()
                .taskId("task-1").name("订单归档").datasourceId("ds-1")
                .hotSchema("BIZ").hotTable("t_order")
                .coldSchema("ARC_COLD").coldTable("t_order")
                .archiveTimeColumn("created_at").retentionDays(90)
                .cutoffTs(LocalDateTime.now().minusDays(90))
                .pkColumn("order_id").pkType(ArchiveTask.PkType.NUMERIC)
                .columns(List.of("order_id", "user_id", "created_at"))
                .chunkSize(20000).verifyMode(ArchiveTask.VerifyMode.SET_DIFF)
                .state(ArchiveTask.State.PENDING)
                .createdAt(Instant.now()).updatedAt(Instant.now())
                .build();
    }

    @Test
    @DisplayName("S-01 建表：schema.sql 中的表全部创建成功")
    void schemaApplied() {
        // 初始化本身不应抛异常；再确认核心表可用
        store.saveTask(sampleTask());
        assertEquals(1, store.listTasks().size());
    }

    @Test
    @DisplayName("S-02 任务读写往返：时间戳与列清单不丢失")
    void taskRoundTrip() {
        ArchiveTask t = sampleTask();
        store.saveTask(t);
        Optional<ArchiveTask> found = store.findTask("task-1");
        assertTrue(found.isPresent());
        ArchiveTask r = found.get();
        assertEquals("订单归档", r.name());
        assertEquals("t_order", r.hotTable());
        assertEquals("ARC_COLD", r.coldSchema());
        assertEquals(90, r.retentionDays());
        assertEquals(ArchiveTask.PkType.NUMERIC, r.pkType());
        assertEquals(List.of("order_id", "user_id", "created_at"), r.columns());
        assertNotNull(r.createdAt(), "created_at 应能正确解析回来");
        assertEquals(t.cutoffTs().toLocalDate(), r.cutoffTs().toLocalDate());
    }

    @Test
    @DisplayName("S-03 任务更新与状态过滤")
    void taskUpdateAndFilter() {
        store.saveTask(sampleTask());
        store.updateTask(sampleTask().toBuilder()
                .state(ArchiveTask.State.SUCCESS).movedRows(120).deletedRows(120).build());
        ArchiveTask r = store.findTask("task-1").orElseThrow();
        assertEquals(ArchiveTask.State.SUCCESS, r.state());
        assertEquals(120, r.movedRows());
        assertEquals(1, store.listTasksByState(ArchiveTask.State.SUCCESS).size());
        assertEquals(0, store.listTasksByState(ArchiveTask.State.FAILED).size());
    }

    @Test
    @DisplayName("S-04 分片读写与状态统计")
    void chunkRoundTrip() {
        ArchiveChunk c = ArchiveChunk.builder()
                .taskId("task-1").chunkId("c0").shardNo(0)
                .rangeLo("1").rangeHi("1000")
                .timeLo(LocalDateTime.now().minusDays(200)).timeHi(LocalDateTime.now().minusDays(90))
                .state(ArchiveChunk.State.PENDING)
                .createdAt(Instant.now()).updatedAt(Instant.now())
                .build();
        store.saveChunks(List.of(c));
        List<ArchiveChunk> list = store.listChunks("task-1");
        assertEquals(1, list.size());
        ArchiveChunk r = list.get(0);
        assertEquals("1", r.rangeLo());
        assertEquals("1000", r.rangeHi());
        assertNotNull(r.timeLo());
        assertEquals(1, store.listChunksByState("task-1", ArchiveChunk.State.PENDING).size());

        store.updateChunk(c.toBuilder().state(ArchiveChunk.State.DONE).rowCount(1000L).build());
        assertEquals(1, store.listChunksByState("task-1", ArchiveChunk.State.DONE).size());
        assertEquals(0, store.listChunksByState("task-1", ArchiveChunk.State.PENDING).size());
    }

    @Test
    @DisplayName("S-05 日志：写入、过滤、分页与增量游标")
    void logCrudAndCursor() {
        store.appendLog("task-1", "c0", "INFO", "任务开始执行");
        store.appendLog("task-1", "c0", "WARN", "分片降级告警");
        store.appendLog("task-2", null, "ERROR", "连接失败");

        assertEquals(3, store.countLogs(null, null, null));
        assertEquals(2, store.countLogs("task-1", null, null));
        assertEquals(1, store.countLogs(null, "ERROR", null));
        assertEquals(1, store.countLogs(null, null, "降级"));

        List<ArchiveStore.LogEntry> page = store.queryLogs(null, null, null, 2, 0);
        assertEquals(2, page.size());
        assertNotNull(page.get(0).createdAt());

        // 增量游标：从头推必须拿到全部日志，且顺序单调
        List<ArchiveStore.LogEntry> all = store.logsAfter("", null, 100);
        assertEquals(3, all.size());
        String prev = "";
        for (ArchiveStore.LogEntry e : all) {
            assertTrue(e.logId().compareTo(prev) > 0, "日志 ID 必须严格单调递增");
            prev = e.logId();
        }
        // 游标推进后不应重复推送
        assertEquals(0, store.logsAfter(prev, null, 100).size());
    }

    @Test
    @DisplayName("S-06 审计记录写入与查询（按时间倒序）")
    void auditRoundTrip() {
        store.appendAudit("admin", "CREATE_TASK", "task-1", "订单归档", true);
        store.appendAudit("viewer", "RUN_TASK", "task-1", "校验失败", false);
        List<ArchiveStore.AuditEntry> list = store.listAudits(10);
        assertEquals(2, list.size());
        // 倒序返回：最新的在前
        assertEquals("viewer", list.get(0).operator());
        assertEquals("RUN_TASK", list.get(0).action());
        assertEquals("FAILED", list.get(0).result());
        assertEquals("admin", list.get(1).operator());
        assertNotNull(list.get(0).createdAt());
    }

    @Test
    @DisplayName("S-07 数据源：密码加密落库、可解密读回")
    void dataSourcePasswordEncrypted() {
        DataSourceConfig ds = DataSourceConfig.builder()
                .id("ds-1").name("测试库").dbType("sqlite")
                .jdbcUrl("jdbc:sqlite:./x.db").username("sa").password("s3cret")
                .bizSchema("main").coldSchema("arc_cold").enabled(true)
                .createdAt(Instant.now()).build();
        store.saveDataSource(ds);

        DataSourceConfig r = store.findDataSource("ds-1").orElseThrow();
        assertEquals("s3cret", r.password(), "密码应能解密读回");
        assertEquals("main", r.bizSchema());
        assertNotNull(r.createdAt());

        // 落库的是密文，不是明文
        try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:"
                + tempDir.resolve("meta.db").toAbsolutePath());
             var st = conn.createStatement();
             var rs = st.executeQuery("SELECT password_enc FROM datasource WHERE id='ds-1'")) {
            rs.next();
            assertFalse("s3cret".equals(rs.getString(1)), "库中不应存明文密码");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("S-08 确认令牌：一次性、限时、绑定操作人与目标")
    void confirmToken() {
        String token = store.createConfirmToken("admin", "RUN_TASK", "task-1", 300);
        assertNotNull(token);
        assertFalse(store.consumeConfirmToken(token, "admin", "RUN_TASK", "other-task"),
                "目标不匹配应拒绝");
        assertTrue(store.consumeConfirmToken(token, "admin", "RUN_TASK", "task-1"));
        assertFalse(store.consumeConfirmToken(token, "admin", "RUN_TASK", "task-1"),
                "令牌一次性消费，第二次必须失败");

        // 绑定操作人
        String t2 = store.createConfirmToken("admin", "DELETE_DATASOURCE", "ds-1", 300);
        assertFalse(store.consumeConfirmToken(t2, "someone-else", "DELETE_DATASOURCE", "ds-1"));

        // 过期
        String t3 = store.createConfirmToken("admin", "RUN_TASK", "task-1", -1);
        assertFalse(store.consumeConfirmToken(t3, "admin", "RUN_TASK", "task-1"));
    }

    @Test
    @DisplayName("S-09 任务锁：以状态跃迁为锁，RUNNING 期间不可重复获取")
    void taskLock() {
        store.saveTask(sampleTask());
        assertTrue(store.tryLockTask("task-1", 600_000), "首次加锁应成功");
        assertFalse(store.tryLockTask("task-1", 600_000), "任务处于 RUNNING 时不应重复加锁");
        // 执行完成后状态变回终态，可再次执行
        store.updateTask(sampleTask().toBuilder().state(ArchiveTask.State.SUCCESS).build());
        assertTrue(store.tryLockTask("task-1", 600_000), "任务回到终态后可再次加锁");
    }

    @Test
    @DisplayName("S-09b 任务锁：超时的 RUNNING 僵尸锁可被重新抢占")
    void staleTaskLockCanBeReclaimed() {
        store.saveTask(sampleTask());
        assertTrue(store.tryLockTask("task-1", 600_000));
        // 把 updated_at 回拨到超时之前，模拟进程崩溃后无人释放锁
        store.updateTask(sampleTask().toBuilder()
                .state(ArchiveTask.State.RUNNING)
                .updatedAt(java.time.Instant.now().minusMillis(700_000))
                .build());
        assertTrue(store.tryLockTask("task-1", 600_000), "超时的 RUNNING 锁应可回收");
    }

    @Test
    @DisplayName("S-10 空结果不报错")
    void emptyResults() {
        assertTrue(store.listTasks().isEmpty());
        assertTrue(store.findTask("none").isEmpty());
        assertTrue(store.listChunks("none").isEmpty());
        assertTrue(store.listAudits(10).isEmpty());
        assertNull(store.findDataSource("none").orElse(null));
    }

    @Test
    @DisplayName("S-11 删除任务：级联清理分片与日志，且不影响其他任务")
    void deleteTaskCascades() {
        store.saveTask(sampleTask());
        ArchiveTask other = sampleTask().toBuilder().taskId("task-2").name("其他任务").build();
        store.saveTask(other);

        ArchiveChunk c = ArchiveChunk.builder()
                .taskId("task-1").chunkId("c0").shardNo(0)
                .state(ArchiveChunk.State.DONE).rowCount(10L)
                .createdAt(Instant.now()).updatedAt(Instant.now())
                .build();
        store.saveChunks(List.of(c));
        store.appendLog("task-1", "c0", "INFO", "分片完成");
        store.appendLog("task-2", null, "INFO", "另一个任务的日志");

        store.deleteTask("task-1");

        // 任务本身没了
        assertTrue(store.findTask("task-1").isEmpty());
        // 分片是级联的：不能留下孤儿分片，否则列表页统计对不上
        assertTrue(store.listChunks("task-1").isEmpty());
        // 日志也是级联的
        assertEquals(0, store.countLogs("task-1", null, null));
        // 其他任务的数据不受影响
        assertTrue(store.findTask("task-2").isPresent());
        assertEquals(1, store.countLogs("task-2", null, null));
    }

    @Test
    @DisplayName("S-12 删除不存在的任务不报错（幂等）")
    void deleteUnknownTaskIsNoop() {
        store.deleteTask("not-exist");
        assertTrue(store.listTasks().isEmpty());
    }

    // ── 数据源密码密钥 ───────────────────────────────────────────────────

    private DataSourceConfig dsWithPassword(String password) {
        return DataSourceConfig.builder()
                .id("ds-1").name("测试库").dbType("mysql")
                .jdbcUrl("jdbc:mysql://127.0.0.1:3306/biz").username("root").password(password)
                .bizSchema("biz").coldSchema("arc_cold").enabled(true)
                .createdAt(Instant.now()).build();
    }

    @Test
    @DisplayName("S-13 未配置密钥：自动落盘密钥文件，服务重启后密码仍可解密")
    void keyFilePersistsAcrossRestart() {
        Path db = tempDir.resolve("auto.db");
        SqliteArchiveStore s1 = new SqliteArchiveStore(db);
        try {
            s1.saveDataSource(dsWithPassword("s3cret"));
            assertTrue(Files.exists(tempDir.resolve("auto.db.key")), "应生成密钥文件");
        } finally {
            s1.close();
        }
        // 模拟服务重启：用同一个元数据库再开一次（不传密钥）
        SqliteArchiveStore s2 = new SqliteArchiveStore(db);
        try {
            DataSourceConfig r = s2.findDataSource("ds-1").orElseThrow();
            assertEquals("s3cret", r.password(), "重启后密码必须仍能解密");
            assertTrue(r.passwordReadable());
        } finally {
            s2.close();
        }
    }

    @Test
    @DisplayName("S-14 密钥不匹配：查询时显式报错，列表不报错且标记密码不可用")
    void keyMismatchIsExplicit() {
        Path db = tempDir.resolve("mix.db");
        String keyA = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";
        String keyB = "YWJjZGVmMDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmM=";
        SqliteArchiveStore s1 = new SqliteArchiveStore(db, keyA);
        try {
            s1.saveDataSource(dsWithPassword("s3cret"));
        } finally {
            s1.close();
        }
        SqliteArchiveStore s2 = new SqliteArchiveStore(db, keyB);
        try {
            // 查询单条：必须显式失败，而不是静默返回 null 密码
            SecretKeyMismatchException e = assertThrows(SecretKeyMismatchException.class,
                    () -> s2.findDataSource("ds-1"));
            assertTrue(e.getMessage().contains("重新填写密码"), "错误信息应给出可操作的处置方式");
            // 列表：不能因单个数据源解密失败而整体 500
            List<DataSourceConfig> list = s2.listDataSources();
            assertEquals(1, list.size());
            assertFalse(list.get(0).passwordReadable(), "应标记密码不可用");
            assertEquals(DataSourceConfig.MASK, list.get(0).password(), "列表只应返回脱敏值");
        } finally {
            s2.close();
        }
    }

    @Test
    @DisplayName("S-15 脱敏占位符绝不能被当成真实密码写库")
    void maskCannotBeStoredAsPassword() {
        assertThrows(IllegalArgumentException.class,
                () -> store.saveDataSource(dsWithPassword(DataSourceConfig.MASK)));
        assertTrue(store.listDataSources().isEmpty());
    }
}
