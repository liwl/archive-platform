package com.archiver.core.spi;

import com.archiver.core.model.ArchiveChunk;
import com.archiver.core.model.ArchiveTask;

import java.util.List;
import java.util.Optional;

/**
 * 归档元数据存储 SPI。
 *
 * <p>实现位于 archive-storage（SQLite）。core 模块不依赖任何具体存储，
 * 保证引擎可独立测试。
 */
public interface ArchiveStore {

    // ── 任务 ───────────────────────────────────────────────────────────────

    void saveTask(ArchiveTask task);

    void updateTask(ArchiveTask task);

    Optional<ArchiveTask> findTask(String taskId);

    List<ArchiveTask> listTasks();

    List<ArchiveTask> listTasksByState(ArchiveTask.State state);

    /**
     * 删除任务及其附属元数据（分片、执行日志）。
     *
     * <p>只删除本地元数据，<b>不触碰业务库</b>：已归档到冷表的数据不受影响。
     * 实现必须级联清理该任务的分片与日志，避免留下孤儿记录。
     *
     * @param taskId 任务 ID
     */
    void deleteTask(String taskId);

    /**
     * 尝试获取任务锁（原子操作）。返回 true 表示获得锁。
     *
     * <p>处于 RUNNING 但 {@code updated_at} 已超过 {@code staleMillis} 的任务视为
     * 僵尸锁并直接回收——否则进程在持锁期间崩溃后，该任务会永久停留在 RUNNING，
     * 调度器再也无法触发续跑。
     */
    boolean tryLockTask(String taskId, long staleMillis);

    void releaseTaskLock(String taskId);

    /** 判断任务锁是否已超时（看门狗用）。 */
    boolean isTaskLockStale(String taskId, long staleMillis);

    // ── 分片 ───────────────────────────────────────────────────────────────

    void saveChunks(List<ArchiveChunk> chunks);

    void updateChunk(ArchiveChunk chunk);

    Optional<ArchiveChunk> findChunk(String taskId, String chunkId);

    List<ArchiveChunk> listChunks(String taskId);

    List<ArchiveChunk> listChunksByState(String taskId, ArchiveChunk.State state);

    /**
     * 删除任务的全部分片记录。
     *
     * <p>用于水位线推进后的重新规划：上一轮的分片范围已经归档完毕，
     * 保留着只会让「当前轮进度」统计失真（doneChunks 与 totalChunks 对不上）。
     * 已归档的数据本身记录在冷表里，删除分片记录不会丢失任何数据。
     *
     * @return 删除的分片数
     */
    int deleteChunks(String taskId);

    /** 重置僵死分片（RUNNING 且超时）为 PENDING。 */
    int resetStaleChunks(String taskId, long staleMillis);

    // ── 日志 ───────────────────────────────────────────────────────────────

    void appendLog(String taskId, String chunkId, String level, String message);

    List<LogEntry> queryLogs(String taskId, String level, String keyword, int limit, int offset);

    long countLogs(String taskId, String level, String keyword);

    /** 清理历史日志，返回删除条数。 */
    int purgeLogs(int retentionDays);

    /** 取最新日志 ID（用于 SSE 增量续推）。 */
    String latestLogId();

    /** 取 ID 大于 sinceId 的日志。 */
    List<LogEntry> logsAfter(String sinceId, String taskId, int limit);

    // ── 审计 ───────────────────────────────────────────────────────────────

    void appendAudit(String operator, String action, String targetId, String detail, boolean success);

    List<AuditEntry> listAudits(int limit);

    /** 日志条目。 */
    record LogEntry(String logId, String taskId, String chunkId, String level,
                    String message, String createdAt) {}

    /** 审计条目。 */
    record AuditEntry(String auditId, String operator, String action, String targetId,
                      String detail, String result, String createdAt) {}
}
