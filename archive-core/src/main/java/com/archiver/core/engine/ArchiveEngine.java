package com.archiver.core.engine;

import com.archiver.core.dialect.DialectException;
import com.archiver.core.dialect.DialectRegistry;
import com.archiver.core.model.ArchiveChunk;
import com.archiver.core.model.ArchiveTask;
import com.archiver.core.model.DataSourceConfig;
import com.archiver.core.spi.ArchiveStore;
import com.archiver.core.spi.DbDialect;
import com.archiver.core.spi.TableMeta;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

/**
 * 归档引擎：编排单个任务的完整执行。
 *
 * <p>执行流程：
 * <pre>
 *   获取任务锁 → 探测元数据 → 规划分片 → 逐分片执行 → 汇总
 * </pre>
 *
 * <p><b>事务边界</b>：每个分片是一个独立事务。分片内 copy/verify/delete 在同一事务中
 * 提交，保证"复制成功但删除失败"时数据仍然在冷表（重复而非丢失）。
 */
public class ArchiveEngine {

    private final ArchiveStore store;
    private final int lockTimeoutMillis;
    /** 当前时间来源。滚动水位线依赖「执行时刻」，测试需要可控时钟。 */
    private final java.util.function.Supplier<LocalDateTime> clock;

    public ArchiveEngine(ArchiveStore store) {
        this(store, 3600_000);
    }

    public ArchiveEngine(ArchiveStore store, int lockTimeoutMillis) {
        this(store, lockTimeoutMillis, LocalDateTime::now);
    }

    /**
     * @param clock 「当前时刻」来源。滚动水位线 = 执行时刻 − 保留期，
     *              因此测试必须能推进时间才能验证「第二次执行归档新变老的数据」。
     */
    public ArchiveEngine(ArchiveStore store, int lockTimeoutMillis,
                         java.util.function.Supplier<LocalDateTime> clock) {
        this.store = store;
        this.lockTimeoutMillis = lockTimeoutMillis;
        this.clock = clock;
    }

    /** 执行结果汇总。 */
    public record RunResult(String taskId, boolean success, long movedRows, long deletedRows,
                            int doneChunks, int totalChunks, String message) {}

    /**
     * 执行一个任务。
     *
     * @param task       任务定义
     * @param dataSource 目标库连接配置
     */
    public RunResult run(ArchiveTask task, DataSourceConfig dataSource) {
        if (!store.tryLockTask(task.taskId(), lockTimeoutMillis)) {
            return new RunResult(task.taskId(), false, 0, 0, task.doneChunks(), task.totalChunks(),
                    "任务已被其他实例持有，跳过");
        }
        // effective：本轮实际生效的任务定义。水位线推进后会与入参 task 不同，
        // 声明在外层，保证 catch 块也能引用。
        ArchiveTask effective = task;
        try {
            store.appendLog(task.taskId(), null, "INFO", "任务开始执行");
            ArchiveTask running = task.toBuilder()
                    .state(ArchiveTask.State.RUNNING)
                    .startedAt(Instant.now())
                    .updatedAt(Instant.now())
                    .build();
            store.updateTask(running);

            try (Connection conn = connect(dataSource)) {
                DbDialect dialect = resolveDialect(dataSource, conn);
                TableMeta meta = dialect.inspect(conn, dataSource.bizSchema(), task.hotTable());

                // 冷表准备（首次运行时创建）
                ensureColdTable(conn, dialect, meta, task, dataSource);

                // 重置僵死分片（RUNNING 且超时）。
                //
                // 必须放在规划决策<b>之前</b>：上一次进程崩溃会留下 RUNNING 状态的死分片，
                // 若不先把它恢复成 PENDING，「有未完成分片」会永远成立，
                // 水位线就再也推进不了 —— cron 定时任务从此空转。
                int reset = store.resetStaleChunks(task.taskId(), 300_000);
                if (reset > 0) {
                    store.appendLog(task.taskId(), null, "WARN", "重置僵死分片 " + reset + " 个");
                }

                // ── 规划策略：滚动水位线 ────────────────────────────────────
                //
                // 保留期是「相对执行时刻」定义的：水位线 = 执行时刻 − 保留期。
                // 若水位线在任务创建时一次性算定并固化，随着时间推移，新变老的数据
                // 永远进不了归档范围，cron 定时任务从第二次触发起就是空转——
                // 归档平台最核心的「周期性瘦身」能力就不存在了。
                //
                // 两种情形必须区分开：
                // ① 有未完成分片（失败重试 / 断点续跑）→ 沿用既有计划与水位线，
                //    范围绝不漂移，否则续跑时已搬的和没搬的对不上号；
                // ② 全部完成或从未执行 → 用当前时刻重算水位线并重新规划，
                //    把新变老的数据纳入范围。
                // 注意：effective 声明在外层（见方法开头），此处只赋值，
                // 否则内层会遮蔽外层变量，catch 块拿到的仍是推进前的水位线。
                List<ArchiveChunk> chunks = store.listChunks(task.taskId());
                boolean unfinished = hasUnfinishedChunks(task.taskId());
                LocalDateTime rollingCutoff = currentCutoff(task.retentionDays());

                if (unfinished) {
                    // ① 有未完成分片（失败重试 / 断点续跑）→ 沿用既有计划与水位线，
                    //    范围绝不漂移。否则续跑时「已搬的和没搬的」对不上号，
                    //    冷侧差集必然非零；而中途改写水位线会让已删的热表行无法追溯。
                    effective = running;
                    store.appendLog(task.taskId(), null, "INFO",
                            "存在未完成分片，沿用上一轮计划与水位线 " + task.cutoffTs() + "（范围不漂移）");
                } else {
                    // ② 全部完成或从未执行 → 按「执行时刻 − 保留期」重算水位线并重新规划，
                    //    把新变老的数据纳入归档范围。
                    //    上一轮的分片已全部归档完毕，删除后按新水位线重新规划；
                    //    已归档的数据本身在冷表里，删除分片记录不会丢数据。
                    boolean hadPlan = !chunks.isEmpty();
                    store.deleteChunks(task.taskId());
                    effective = running.toBuilder()
                            .cutoffTs(rollingCutoff)
                            .totalChunks(0)
                            .doneChunks(0)
                            .updatedAt(Instant.now())
                            .build();
                    store.updateTask(effective);
                    chunks = List.of();
                    if (hadPlan && !task.cutoffTs().equals(rollingCutoff)) {
                        store.appendLog(task.taskId(), null, "INFO", "水位线推进："
                                + task.cutoffTs() + " → " + rollingCutoff
                                + "，按保留期 " + task.retentionDays() + " 天重新规划归档范围");
                    }
                }

                // 分片规划（仅在尚未规划时）
                if (chunks.isEmpty()) {
                    ChunkPlanner planner = new ChunkPlanner();
                    ChunkPlanner.Plan plan = planner.plan(conn, dialect, meta, effective);
                    if (plan.warning() != null && !plan.warning().isBlank()) {
                        store.appendLog(task.taskId(), null, "WARN", plan.warning());
                    }
                    String batchId = UUID.randomUUID().toString().replace("-", "");
                    chunks = buildChunks(effective, plan, batchId);
                    store.saveChunks(chunks);
                    ArchiveTask planned = effective.toBuilder()
                            .totalChunks(chunks.size())
                            .updatedAt(Instant.now())
                            .build();
                    store.updateTask(planned);
                    store.appendLog(task.taskId(), null, "INFO",
                            "分片规划完成，共 " + chunks.size() + " 个分片，模式=" + plan.shardKeyType()
                                    + "，水位线=" + effective.cutoffTs());
                }

                // 没有可归档的行（全部还在保留期内）：正常结束，不视为失败
                // 注意：这里必须显式判空 —— 下面取 chunks.get(0) 派生命批次号，
                // 空列表会抛 IndexOutOfBoundsException，任务被误判为执行异常
                if (chunks.isEmpty()) {
                    ArchiveTask nothing = store.findTask(task.taskId()).orElse(effective);
                    store.updateTask(nothing.toBuilder()
                            .state(ArchiveTask.State.SUCCESS)
                            .finishedAt(Instant.now())
                            .updatedAt(Instant.now())
                            .build());
                    store.appendLog(task.taskId(), null, "INFO",
                            "没有超过保留期的数据，无需归档，任务正常结束");
                    return new RunResult(task.taskId(), true, 0, 0, 0, 0, "无满足归档条件的行");
                }

                // 逐分片执行
                ChunkExecutor executor = new ChunkExecutor(dialect);
                long totalMoved = 0;
                long totalDeleted = 0;
                int doneCount = 0;
                String batchId = chunks.get(0).chunkId().substring(0, Math.min(12, chunks.get(0).chunkId().length()));

                for (ArchiveChunk chunk : store.listChunksByState(task.taskId(), ArchiveChunk.State.PENDING)) {
                    ArchiveChunk runningChunk = chunk.toBuilder()
                            .state(ArchiveChunk.State.RUNNING)
                            .updatedAt(Instant.now())
                            .build();
                    store.updateChunk(runningChunk);

                    try {
                        ChunkExecutor.Result r = runOneChunk(conn, executor, meta, effective, chunk, batchId);
                        totalMoved += r.movedRows();
                        totalDeleted += r.deletedRows();
                        doneCount++;

                        store.updateChunk(chunk.toBuilder()
                                .state(ArchiveChunk.State.DONE)
                                .rowCount(r.movedRows())
                                .verifyResult(r.detail())
                                .updatedAt(Instant.now())
                                .build());

                        ArchiveTask t = store.findTask(task.taskId()).orElse(effective);
                        store.updateTask(t.toBuilder()
                                .doneChunks(t.doneChunks() + 1)
                                .movedRows(t.movedRows() + r.movedRows())
                                .deletedRows(t.deletedRows() + r.deletedRows())
                                .updatedAt(Instant.now())
                                .build());

                        store.appendLog(task.taskId(), chunk.chunkId(), "INFO",
                                "分片完成，搬移 " + r.movedRows() + " 行，删除 " + r.deletedRows()
                                        + " 行，" + r.detail());
                    } catch (ChunkExecutor.VerificationFailedException e) {
                        store.updateChunk(chunk.toBuilder()
                                .state(ArchiveChunk.State.FAILED)
                                .verifyResult(e.getMessage())
                                .retryCount(chunk.retryCount() + 1)
                                .updatedAt(Instant.now())
                                .build());
                        store.appendLog(task.taskId(), chunk.chunkId(), "ERROR", e.getMessage());
                        ArchiveTask t = store.findTask(task.taskId()).orElse(effective);
                        store.updateTask(t.toBuilder()
                                .state(ArchiveTask.State.FAILED)
                                .errorMsg(e.getMessage())
                                .updatedAt(Instant.now())
                                .build());
                        store.appendLog(task.taskId(), null, "ERROR",
                                "任务因校验失败中止，热表数据未删除，等待人工修复");
                        return new RunResult(task.taskId(), false, totalMoved, totalDeleted,
                                doneCount, chunks.size(), "校验失败：" + e.getMessage());
                    } catch (Exception e) {
                        store.updateChunk(chunk.toBuilder()
                                .state(ArchiveChunk.State.FAILED)
                                .retryCount(chunk.retryCount() + 1)
                                .updatedAt(Instant.now())
                                .build());
                        store.appendLog(task.taskId(), chunk.chunkId(), "ERROR",
                                "分片执行异常: " + e.getMessage());
                        ArchiveTask t = store.findTask(task.taskId()).orElse(effective);
                        store.updateTask(t.toBuilder()
                                .state(ArchiveTask.State.FAILED)
                                .errorMsg(e.getMessage())
                                .updatedAt(Instant.now())
                                .build());
                        return new RunResult(task.taskId(), false, totalMoved, totalDeleted,
                                doneCount, chunks.size(), "执行异常: " + e.getMessage());
                    }
                }

                ArchiveTask done = store.findTask(task.taskId()).orElse(effective);
                boolean allDone = store.listChunksByState(task.taskId(), ArchiveChunk.State.PENDING).isEmpty()
                        && store.listChunksByState(task.taskId(), ArchiveChunk.State.FAILED).isEmpty();
                store.updateTask(done.toBuilder()
                        .state(allDone ? ArchiveTask.State.SUCCESS : ArchiveTask.State.FAILED)
                        .finishedAt(Instant.now())
                        .updatedAt(Instant.now())
                        .build());
                store.appendLog(task.taskId(), null, "INFO",
                        "任务结束，搬移 " + totalMoved + " 行，删除 " + totalDeleted + " 行");

                return new RunResult(task.taskId(), allDone, totalMoved, totalDeleted,
                        doneCount, chunks.size(), allDone ? "执行成功" : "存在未完成分片");
            }
        } catch (Exception e) {
            store.appendLog(task.taskId(), null, "ERROR", "任务执行异常: " + e.getMessage());
            ArchiveTask t = store.findTask(task.taskId()).orElse(effective);
            store.updateTask(t.toBuilder()
                    .state(ArchiveTask.State.FAILED)
                    .errorMsg(e.getMessage())
                    .updatedAt(Instant.now())
                    .build());
            return new RunResult(task.taskId(), false, 0, 0, 0, 0, "执行异常: " + e.getMessage());
        } finally {
            store.releaseTaskLock(task.taskId());
        }
    }

    /**
     * 判断任务是否存在未完成的分片（PENDING / FAILED / RUNNING）。
     *
     * <p>存在未完成分片时，<b>不能</b>重新规划：失败重试与断点续跑必须沿用
     * 原有的分片范围，否则「已搬的和没搬的」对不上号，校验必然失败。
     */
    private boolean hasUnfinishedChunks(String taskId) {
        return !store.listChunksByState(taskId, ArchiveChunk.State.PENDING).isEmpty()
                || !store.listChunksByState(taskId, ArchiveChunk.State.FAILED).isEmpty()
                || !store.listChunksByState(taskId, ArchiveChunk.State.RUNNING).isEmpty();
    }

    private ChunkExecutor.Result runOneChunk(Connection conn, ChunkExecutor executor, TableMeta meta,
                                             ArchiveTask task, ArchiveChunk chunk, String batchId)
            throws SQLException {
        boolean autoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            ChunkExecutor.Result r = executor.execute(conn, meta, task, chunk, batchId);
            conn.commit();
            return r;
        } catch (Exception e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(autoCommit);
        }
    }

    private List<ArchiveChunk> buildChunks(ArchiveTask task, ChunkPlanner.Plan plan, String batchId) {
        Instant now = Instant.now();
        return plan.items().stream().map(item -> {
            String chunkId = batchId + "-" + String.format("%06d", item.shardNo());
            return ArchiveChunk.builder()
                    .taskId(task.taskId())
                    .chunkId(chunkId)
                    .shardNo(item.shardNo())
                    .rangeLo(item.pkLo() == null ? null : String.valueOf(item.pkLo()))
                    .rangeHi(item.pkHi() == null ? null : String.valueOf(item.pkHi()))
                    .timeLo(item.timeLo())
                    .timeHi(item.timeHi())
                    .state(ArchiveChunk.State.PENDING)
                    .createdAt(now)
                    .updatedAt(now)
                    .build();
        }).toList();
    }

    /** 连接目标库。 */
    public Connection connect(DataSourceConfig ds) throws SQLException {
        Properties props = new Properties();
        if (ds.username() != null) props.setProperty("user", ds.username());
        if (ds.password() != null) props.setProperty("password", ds.password());
        return DriverManager.getConnection(ds.jdbcUrl(), props);
    }

    /** 解析方言：优先使用显式类型，其次自动识别。 */
    public DbDialect resolveDialect(DataSourceConfig ds, Connection conn) {
        if (ds.dbType() != null && !ds.dbType().isBlank()) {
            String type = ds.dbType().trim().toLowerCase(java.util.Locale.ROOT);
            // 这两类方言的真实模式依赖连接信息：OceanBase 由 URL 的 OB_USER_MODE
            // 决定，Kingbase 由兼容模式探测决定。byName() 没有连接只能给出默认值，
            // 因此统一走 detect(conn)，避免明明探测到了模式却被显式类型覆盖掉。
            if ("oceanbase".equals(type) || "kingbase".equals(type)) {
                return DialectRegistry.detect(conn);
            }
            try {
                return DialectRegistry.byName(type);
            } catch (DialectException ignored) {
                // 落到自动识别
            }
        }
        return DialectRegistry.detect(conn);
    }

    /** 确保冷 schema 与冷表存在。 */
    public void ensureColdTable(Connection conn, DbDialect dialect, TableMeta meta,
                                ArchiveTask task, DataSourceConfig ds) {
        String coldSchema = task.coldSchema() != null ? task.coldSchema() : ds.coldSchema();
        try {
            if (!schemaExists(conn, dialect, coldSchema)) {
                try (Statement st = conn.createStatement()) {
                    st.execute(dialect.buildCreateSchemaSql(conn, coldSchema));
                    store.appendLog(task.taskId(), null, "INFO", "已创建冷 schema: " + coldSchema);
                }
            }
            if (!tableExists(conn, dialect, coldSchema, task.coldTable())) {
                try (Statement st = conn.createStatement()) {
                    st.execute(dialect.buildCreateColdTableSql(meta, coldSchema, task.coldTable(),
                            dialect.extraColumnDefinitions()));
                    store.appendLog(task.taskId(), null, "INFO",
                            "已创建冷表: " + coldSchema + "." + task.coldTable());
                }
            }
        } catch (SQLException e) {
            throw new DialectException("准备冷表失败: " + coldSchema + "." + task.coldTable(), e);
        }
    }

    private boolean schemaExists(Connection conn, DbDialect dialect, String schema) {
        try {
            List<TableMeta> tables = dialect.listTables(conn, schema);
            return !tables.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    private boolean tableExists(Connection conn, DbDialect dialect, String schema, String table) {
        try {
            dialect.inspect(conn, schema, table);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 计算水位线：当前时间 - 保留期（静态版，使用系统时钟）。 */
    public static LocalDateTime cutoffOf(int retentionDays) {
        if (retentionDays <= 0) {
            throw new IllegalArgumentException("保留期必须为正数: " + retentionDays);
        }
        return LocalDateTime.now().minusDays(retentionDays);
    }

    /**
     * 计算本轮执行的水位线：<b>本引擎的当前时刻</b> − 保留期。
     *
     * <p>用引擎自己的时钟而不是系统时钟，是为了让测试能确定性地推进时间：
     * 滚动水位线的全部意义就是「随时间推移，归档范围自动前移」。
     */
    public LocalDateTime currentCutoff(int retentionDays) {
        if (retentionDays <= 0) {
            throw new IllegalArgumentException("保留期必须为正数: " + retentionDays);
        }
        return clock.get().minusDays(retentionDays);
    }
}
