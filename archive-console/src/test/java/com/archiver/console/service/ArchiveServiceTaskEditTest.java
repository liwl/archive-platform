package com.archiver.console.service;

import com.archiver.console.ArchiveProperties;
import com.archiver.core.engine.ArchiveEngine;
import com.archiver.core.model.ArchiveChunk;
import com.archiver.core.model.ArchiveTask;
import com.archiver.storage.sqlite.SqliteArchiveStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 归档任务的编辑与删除规则。
 *
 * <p>覆盖三条硬约束：
 * <ol>
 *   <li>结构性字段只在任务从未执行过时可改（否则分片范围与实际归档范围脱节）；
 *       <b>保留期不在此列</b> —— 它是「相对执行时刻」的范围参数，随时可改；</li>
 *   <li>部分更新用「null = 不修改」语义，不能把 false 当成「未提供」而误改开关；</li>
 *   <li>删除只清理本地元数据，不触碰业务库。</li>
 * </ol>
 */
class ArchiveServiceTaskEditTest {

    @TempDir
    Path tempDir;

    private SqliteArchiveStore store;
    private ArchiveService service;

    @BeforeEach
    void setUp() {
        store = new SqliteArchiveStore(tempDir.resolve("meta.db"),
                "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=");
        service = new ArchiveService(store, new ArchiveEngine(store), new ArchiveProperties());
    }

    @AfterEach
    void tearDown() {
        if (store != null) store.close();
    }

    private ArchiveTask newTask(String taskId) {
        ArchiveTask t = ArchiveTask.builder()
                .taskId(taskId).name("订单归档").datasourceId("ds-1")
                .hotSchema("BIZ").hotTable("t_order")
                .coldSchema("ARC_COLD").coldTable("t_order")
                .archiveTimeColumn("created_at").retentionDays(90)
                .cutoffTs(LocalDateTime.now().minusDays(90))
                .pkColumn("order_id").pkType(ArchiveTask.PkType.NUMERIC)
                .columns(List.of("order_id", "created_at"))
                .chunkSize(20000).verifyMode(ArchiveTask.VerifyMode.SET_DIFF)
                .deleteEnabled(true).enabled(true)
                .state(ArchiveTask.State.PENDING)
                .createdAt(Instant.now()).updatedAt(Instant.now())
                .build();
        store.saveTask(t);
        return t;
    }

    /** 全空请求：等价于「什么都不改」。 */
    private static ArchiveService.TaskUpdateRequest empty() {
        return new ArchiveService.TaskUpdateRequest(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null);
    }

    private static ArchiveService.TaskUpdateRequest retention(int days) {
        return new ArchiveService.TaskUpdateRequest(null, null, null, null, null, null, null,
                days, null, null, null, null, null, null, null);
    }

    /** 显式携带水位线的更新请求（应被拒绝）。 */
    private static ArchiveService.TaskUpdateRequest withCutoff(int days, LocalDateTime cutoff) {
        return new ArchiveService.TaskUpdateRequest(null, null, null, null, null, null, null,
                days, cutoff, null, null, null, null, null, null);
    }

    /** 结构性字段变更请求（冷表 / 时间列 / 主键）。 */
    private static ArchiveService.TaskUpdateRequest structural() {
        return new ArchiveService.TaskUpdateRequest(null, null, null, null, null, null, null,
                null, null, "ARC_COLD2", "t_order_archive", "updated_at", "id",
                ArchiveTask.PkType.STRING, null);
    }

    @Test
    @DisplayName("T-01 未执行过的任务：保留期可改，水位线按新保留期重算")
    void retentionChangeRecomputesCutoff() {
        ArchiveTask t = newTask("task-1");
        ArchiveTask u = service.updateTask("task-1", retention(30));

        assertEquals(30, u.retentionDays());
        assertEquals(LocalDateTime.now().minusDays(30).toLocalDate(), u.cutoffTs().toLocalDate(),
                "保留期变了，水位线必须跟着重算，否则界面显示与实际归档范围脱节");
        assertTrue(u.cutoffTs().isAfter(t.cutoffTs()), "保留期缩短，水位线应后移");
    }

    @Test
    @DisplayName("T-02 未执行过的任务：冷表、时间列、主键等结构性字段可改")
    void structuralFieldsEditableBeforeRun() {
        newTask("task-1");
        ArchiveService.TaskUpdateRequest req = new ArchiveService.TaskUpdateRequest(
                null, null, null, null, null, null, null, null, null,
                "ARC_COLD2", "t_order_archive", "updated_at", "id", ArchiveTask.PkType.STRING, null);

        ArchiveTask u = service.updateTask("task-1", req);
        assertEquals("ARC_COLD2", u.coldSchema());
        assertEquals("t_order_archive", u.coldTable());
        assertEquals("updated_at", u.archiveTimeColumn());
        assertEquals("id", u.pkColumn());
        assertEquals(ArchiveTask.PkType.STRING, u.pkType());
        // 换了归档时间列 → 该列必须自动纳入参与归档的列集合，
        // 否则冷表该列恒为 NULL，冷侧校验的范围条件直接失效
        assertTrue(u.columns().contains("updated_at"),
                "新归档时间列必须参与归档: " + u.columns());
    }

    @Test
    @DisplayName("T-03 已执行过的任务：结构性字段被拒，保留期仍可改")
    void structuralFieldsLockedAfterExecution() {
        ArchiveTask t = newTask("task-1");
        store.updateTask(t.toBuilder().movedRows(100).deletedRows(100).totalChunks(3).build());

        // 结构性字段（冷表 / 时间列 / 主键）仍被拒
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.updateTask("task-1", structural()));
        assertTrue(e.getMessage().contains("冷表"),
                "错误信息应指出是哪个字段被锁：" + e.getMessage());

        // 保留期不再被锁：它是「相对执行时刻」的范围参数，随时可改
        ArchiveTask u = service.updateTask("task-1", retention(30));
        assertEquals(30, u.retentionDays(), "已执行过的任务也允许改保留期");
        assertEquals(LocalDateTime.now().minusDays(30).toLocalDate(), u.cutoffTs().toLocalDate(),
                "无在途分片时，水位线立即按新保留期重算");

        // 运营类字段不受影响
        ArchiveTask u2 = service.updateTask("task-1",
                new ArchiveService.TaskUpdateRequest("改名了", null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null));
        assertEquals("改名了", u2.name());
    }

    @Test
    @DisplayName("T-09 显式传水位线被拒：水位线是保留期的推导量，不允许单独设置")
    void explicitCutoffRejected() {
        newTask("task-1");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.updateTask("task-1",
                        withCutoff(30, LocalDateTime.now().minusDays(30))));
        assertTrue(e.getMessage().contains("保留期"),
                "错误信息应指向正确入口（改保留期）：" + e.getMessage());
    }

    @Test
    @DisplayName("T-10 有在途分片时改保留期：水位线不漂移，新保留期延后生效")
    void retentionChangeWithInFlightPlanKeepsCutoff() {
        ArchiveTask t = newTask("task-1");
        LocalDateTime originalCutoff = t.cutoffTs();
        // 造一个未完成分片（模拟失败重试 / 断点续跑）
        store.saveChunks(List.of(ArchiveChunk.builder()
                .taskId("task-1").chunkId("c0").shardNo(0)
                .state(ArchiveChunk.State.FAILED)
                .createdAt(Instant.now()).updatedAt(Instant.now()).build()));

        ArchiveTask u = service.updateTask("task-1", retention(30));

        assertEquals(30, u.retentionDays(), "保留期照改");
        // SQLite 元数据库把时间截断到秒精度，按秒比较
        assertEquals(originalCutoff.truncatedTo(java.time.temporal.ChronoUnit.SECONDS),
                u.cutoffTs().truncatedTo(java.time.temporal.ChronoUnit.SECONDS),
                "有在途分片时水位线必须钉死：分片范围已按旧水位线固化，改写会让冷热差集必然非零");
    }

    @Test
    @DisplayName("T-04 部分更新：null 表示不修改，不会把开关误写成 false")
    void partialUpdateKeepsUnspecifiedFields() {
        newTask("task-1");
        ArchiveTask u = service.updateTask("task-1",
                new ArchiveService.TaskUpdateRequest("新名字", null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null));
        assertEquals("新名字", u.name());
        assertTrue(u.deleteEnabled(), "未提供 deleteEnabled 时必须保持原值");
        assertTrue(u.enabled(), "未提供 enabled 时必须保持原值");
        assertEquals(90, u.retentionDays());
        assertEquals(20000, u.chunkSize());

        // 显式传 false 才关闭
        ArchiveTask u2 = service.updateTask("task-1",
                new ArchiveService.TaskUpdateRequest(null, null, null, null, null, false, null,
                        null, null, null, null, null, null, null, null));
        assertFalse(u2.deleteEnabled());
        assertTrue(u2.enabled(), "只关 deleteEnabled 不应影响 enabled");
    }

    @Test
    @DisplayName("T-05 删除任务：元数据与分片日志一并清理，并留下审计")
    void deleteTaskCleansMetadata() {
        newTask("task-1");
        store.saveChunks(List.of(ArchiveChunk.builder()
                .taskId("task-1").chunkId("c0").shardNo(0)
                .state(ArchiveChunk.State.DONE).rowCount(10L)
                .createdAt(Instant.now()).updatedAt(Instant.now()).build()));
        store.appendLog("task-1", "c0", "INFO", "分片完成");

        service.deleteTask("task-1");

        assertTrue(store.findTask("task-1").isEmpty());
        assertTrue(store.listChunks("task-1").isEmpty());
        assertEquals(0, store.countLogs("task-1", null, null));
        assertTrue(store.listAudits(10).stream()
                .anyMatch(a -> "DELETE_TASK".equals(a.action()) && "task-1".equals(a.targetId())),
                "删除操作必须留审计");
    }

    @Test
    @DisplayName("T-06 运行中的任务：不可删除、不可修改")
    void runningTaskIsProtected() {
        ArchiveTask t = newTask("task-1");
        store.updateTask(t.toBuilder().state(ArchiveTask.State.RUNNING).build());

        assertThrows(IllegalArgumentException.class, () -> service.deleteTask("task-1"));
        assertThrows(IllegalArgumentException.class, () -> service.updateTask("task-1", empty()));
        assertTrue(store.findTask("task-1").isPresent(), "运行中的任务不应被误删");
    }

    @Test
    @DisplayName("T-07 非法保留期被拒；删除不存在的任务给出明确提示")
    void invalidInputRejected() {
        newTask("task-1");
        assertThrows(IllegalArgumentException.class, () -> service.updateTask("task-1", retention(0)));
        assertThrows(IllegalArgumentException.class, () -> service.updateTask("task-1", retention(-1)));
        assertThrows(IllegalArgumentException.class, () -> service.deleteTask("task-not-exist"));
    }

    @Test
    @DisplayName("T-08 结构性锁定原因可查询，供前端置灰输入框")
    void lockReasonExposed() {
        newTask("task-1");
        assertTrue(service.structuralLockReason("task-1") == null, "未执行过的任务不应锁定");

        ArchiveTask t = store.findTask("task-1").orElseThrow();
        store.updateTask(t.toBuilder().movedRows(1).build());
        String reason = service.structuralLockReason("task-1");
        assertTrue(reason != null && reason.contains("已执行过"), "锁定原因应说明原因：" + reason);
    }
}
