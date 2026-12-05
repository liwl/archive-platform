package com.archiver.console.service;

import com.archiver.console.ArchiveProperties;
import com.archiver.core.dialect.DialectRegistry;
import com.archiver.core.engine.ArchiveEngine;
import com.archiver.core.engine.ChunkPlanner;
import com.archiver.core.model.ArchiveChunk;
import com.archiver.core.model.ArchiveTask;
import com.archiver.core.model.DataSourceConfig;
import com.archiver.core.spi.DbDialect;
import com.archiver.core.spi.TableMeta;
import com.archiver.storage.sqlite.SqliteArchiveStore;

import java.sql.Connection;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 归档业务服务：控制台 API 与调度器的共同依赖。
 */
public class ArchiveService {

    private final SqliteArchiveStore store;
    private final ArchiveEngine engine;
    private final ArchiveProperties props;

    public ArchiveService(SqliteArchiveStore store, ArchiveEngine engine, ArchiveProperties props) {
        this.store = store;
        this.engine = engine;
        this.props = props;
    }

    public SqliteArchiveStore store() { return store; }

    public ArchiveEngine engine() { return engine; }

    // ── 数据源 ─────────────────────────────────────────────────────────────

    public List<DataSourceConfig> listDataSources() {
        return store.listDataSources();
    }

    public Optional<DataSourceConfig> findDataSource(String id) {
        return store.findDataSource(id);
    }

    public void saveDataSource(DataSourceConfig ds) {
        store.saveDataSource(ds);
        store.appendAudit(currentOperator(), "SAVE_DATASOURCE", ds.id(),
                ds.name() + " / " + ds.jdbcUrl(), true);
    }

    public void deleteDataSource(String id) {
        store.deleteDataSource(id);
        store.appendAudit(currentOperator(), "DELETE_DATASOURCE", id, null, true);
    }

    /** 测试数据源连接并返回探测到的方言信息。 */
    public Map<String, Object> testDataSource(DataSourceConfig ds) {
        Map<String, Object> result = new LinkedHashMap<>();
        try (Connection conn = engine.connect(ds)) {
            DbDialect dialect = engine.resolveDialect(ds, conn);
            result.put("success", true);
            result.put("dialect", dialect.name());
            result.put("displayName", dialect.displayName());
            result.put("upsertStyle", dialect.upsertStyle().name());
            result.put("setDifferenceSyntax", dialect.setDifferenceSyntax());
            result.put("schemaConcept", dialect.schemaConcept());
            result.put("supportsSkipLocked", dialect.supportsSkipLocked());
            result.put("product", conn.getMetaData().getDatabaseProductName());
            result.put("version", conn.getMetaData().getDatabaseProductVersion());
            String compat = dialect.detectCompatMode(conn);
            if (compat != null) result.put("compatMode", compat);
            store.appendAudit(currentOperator(), "TEST_DATASOURCE", ds.id(), "连接成功", true);
        } catch (Exception e) {
            result.put("success", false);
            result.put("message", e.getMessage());
            store.appendAudit(currentOperator(), "TEST_DATASOURCE", ds.id(),
                    "连接失败: " + e.getMessage(), false);
        }
        return result;
    }

    /** 列出数据源下的表（供向导第 2 步选表）。 */
    public List<Map<String, Object>> listSourceTables(String datasourceId, String schema) {
        DataSourceConfig ds = store.findDataSource(datasourceId)
                .orElseThrow(() -> new IllegalArgumentException("数据源不存在: " + datasourceId));
        String sch = schema != null && !schema.isBlank() ? schema : ds.bizSchema();
        List<Map<String, Object>> result = new ArrayList<>();
        try (Connection conn = engine.connect(ds)) {
            DbDialect dialect = engine.resolveDialect(ds, conn);
            for (TableMeta meta : dialect.listTables(conn, sch)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("schema", meta.schema());
                m.put("table", meta.table());
                m.put("columns", meta.businessColumns());
                m.put("primaryKeys", meta.primaryKeys());
                m.put("partitioned", meta.partitioned());
                m.put("indexes", meta.indexes().stream().map(i -> Map.of(
                        "name", i.name(), "columns", i.columns(),
                        "unique", i.unique())).toList());
                // 列类型与「是否时间类型」：供选归档时间列时区分 datetime 与 varchar
                Map<String, Object> colTypes = new LinkedHashMap<>();
                Map<String, Boolean> colIsTime = new LinkedHashMap<>();
                for (TableMeta.ColumnMeta cm : meta.columns()) {
                    colTypes.put(cm.name(), cm.typeName());
                    colIsTime.put(cm.name(), cm.isTimestamp());
                }
                m.put("columnTypes", colTypes);
                m.put("columnIsTime", colIsTime);
                result.add(m);
            }
        } catch (Exception e) {
            throw new IllegalStateException("列举表失败: " + e.getMessage(), e);
        }
        return result;
    }

    // ── 任务 ───────────────────────────────────────────────────────────────

    public List<ArchiveTask> listTasks() {
        return store.listTasks();
    }

    public Optional<ArchiveTask> findTask(String taskId) {
        return store.findTask(taskId);
    }

    public List<ArchiveChunk> listChunks(String taskId) {
        return store.listChunks(taskId);
    }

    /** 新建任务。 */
    public ArchiveTask createTask(TaskCreateRequest req) {
        DataSourceConfig ds = store.findDataSource(req.datasourceId())
                .orElseThrow(() -> new IllegalArgumentException("数据源不存在: " + req.datasourceId()));

        if (req.retentionDays() <= 0) {
            throw new IllegalArgumentException("保留期必须为正数");
        }
        if (req.chunkSize() <= 0) {
            throw new IllegalArgumentException("分片大小必须为正数");
        }
        requireTimeColumnArchived(req.archiveTimeColumn(), req.columns());

        String taskId = "task-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        // 水位线是推导量：创建时先按「当前时刻 − 保留期」落一个初值，
        // 之后每轮执行都会按执行时刻重算并重新规划分片。
        if (req.cutoffTs() != null) {
            throw new IllegalArgumentException(
                    "水位线由保留期自动推导（执行时刻 − 保留期），不支持单独设置；"
                            + "请通过保留期天数控制归档范围");
        }
        LocalDateTime cutoff = ArchiveEngine.cutoffOf(req.retentionDays());

        String hotSchema = req.hotSchema() != null && !req.hotSchema().isBlank()
                ? req.hotSchema() : ds.bizSchema();
        String coldSchema = req.coldSchema() != null && !req.coldSchema().isBlank()
                ? req.coldSchema() : ds.coldSchema();

        ArchiveTask task = ArchiveTask.builder()
                .taskId(taskId)
                .name(req.name() != null && !req.name().isBlank() ? req.name() : req.hotTable() + " 归档")
                .datasourceId(ds.id())
                .hotSchema(hotSchema)
                .hotTable(req.hotTable())
                .coldSchema(coldSchema)
                .coldTable(req.coldTable() != null && !req.coldTable().isBlank()
                        ? req.coldTable() : req.hotTable())
                .archiveTimeColumn(req.archiveTimeColumn())
                .retentionDays(req.retentionDays())
                .cutoffTs(cutoff)
                .pkColumn(req.pkColumn())
                .pkType(req.pkType() == null ? ArchiveTask.PkType.NUMERIC : req.pkType())
                .columns(req.columns() == null ? List.of() : req.columns())
                .shardKeyType(req.shardKeyType() == null
                        ? ArchiveTask.ShardKeyType.AUTO : req.shardKeyType())
                .chunkSize(req.chunkSize() <= 0 ? 20000 : req.chunkSize())
                .verifyMode(req.verifyMode() == null ? ArchiveTask.VerifyMode.SET_DIFF : req.verifyMode())
                .verifySampleSize(req.verifySampleSize() <= 0 ? 100 : req.verifySampleSize())
                .cron(req.cron())
                .deleteEnabled(req.deleteEnabled())
                .enabled(req.enabled())
                .state(ArchiveTask.State.PENDING)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();

        store.saveTask(task);
        store.appendLog(taskId, null, "INFO",
                "任务创建：水位线 " + cutoff + "，保留期 " + req.retentionDays() + " 天");
        store.appendAudit(currentOperator(), "CREATE_TASK", taskId, task.name(), true);
        return task;
    }

    /**
     * 更新任务。
     *
     * <p><b>字段分三类</b>：
     * <ul>
     *   <li><b>运营类</b>（名称、分片大小、校验模式、抽样数、调度表达式、删除开关、启用开关）：
     *       随时可改，不影响已规划的归档范围。</li>
     *   <li><b>保留期</b>：随时可改。它定义的是「相对执行时刻」的归档范围，
     *       每轮执行按「执行时刻 − 保留期」重算水位线并重新规划分片，
     *       因此 cron 定时任务能持续归档新变老的数据。</li>
     *   <li><b>结构性</b>（冷表、归档时间列、主键、归档列集合）：
     *       仅在任务<b>从未执行过</b>时允许改。理由是分片一旦生成即固化归档范围，
     *       此时再改时间列会让「分片范围」与实际归档范围脱节
     *       （界面显示的范围和真正被搬走的数据对不上）。</li>
     * </ul>
     *
     * <p><b>水位线不再是可编辑字段</b>：它是保留期的推导量
     * （{@code 执行时刻 − 保留期}）。若允许单独设置，用户设的水位线与
     * 实际执行用的水位线会分叉，界面显示与实际归档范围对不上。
     * 传入 {@code cutoffTs} 会被明确拒绝，而不是静默忽略。
     *
     * <p>所有字段使用「null = 不修改」语义（包装类型），避免把 false 当成
     * 「未提供」而误改开关。
     */
    public ArchiveTask updateTask(String taskId, TaskUpdateRequest req) {
        ArchiveTask old = store.findTask(taskId)
                .orElseThrow(() -> new IllegalArgumentException("任务不存在: " + taskId));
        if (old.state() == ArchiveTask.State.RUNNING) {
            throw new IllegalArgumentException("任务正在执行中，不能修改配置");
        }
        boolean locked = structuralLockReason(taskId) != null;

        List<String> changed = new ArrayList<>();
        List<String> structural = new ArrayList<>();
        List<String> notes = new ArrayList<>();

        // ── 运营类字段 ──────────────────────────────────────────────────
        String name = old.name();
        if (req.name() != null && !req.name().isBlank() && !req.name().equals(old.name())) {
            name = req.name();
            changed.add("名称");
        }
        int chunkSize = old.chunkSize();
        if (req.chunkSize() != null && req.chunkSize() > 0 && req.chunkSize() != old.chunkSize()) {
            chunkSize = req.chunkSize();
            changed.add("分片大小");
        }
        ArchiveTask.VerifyMode verifyMode = old.verifyMode();
        if (req.verifyMode() != null && req.verifyMode() != old.verifyMode()) {
            verifyMode = req.verifyMode();
            changed.add("校验模式");
        }
        int sampleSize = old.verifySampleSize();
        if (req.verifySampleSize() != null && req.verifySampleSize() > 0
                && req.verifySampleSize() != old.verifySampleSize()) {
            sampleSize = req.verifySampleSize();
            changed.add("抽样大小");
        }
        String cron = old.cron();
        if (req.cron() != null && !req.cron().equals(old.cron() == null ? "" : old.cron())) {
            cron = req.cron().isBlank() ? null : req.cron();
            changed.add("调度表达式");
        }
        boolean deleteEnabled = old.deleteEnabled();
        if (req.deleteEnabled() != null && req.deleteEnabled() != old.deleteEnabled()) {
            deleteEnabled = req.deleteEnabled();
            changed.add("删除热表开关");
        }
        boolean enabled = old.enabled();
        if (req.enabled() != null && req.enabled() != old.enabled()) {
            enabled = req.enabled();
            changed.add("启用开关");
        }

        // ── 保留期与水位线（滚动语义） ──────────────────────────────────
        //
        // 保留期不再属于结构性字段：它定义的是「相对执行时刻」的归档范围，
        // 每轮执行按「执行时刻 − 保留期」重算水位线，随时可改。
        //
        // 水位线因此是<b>推导量</b>，不再是用户可独立设置的结构性字段：
        // 若允许单独设置，「用户设的水位线」与「实际执行用的水位线」会分叉，
        // 界面显示的归档范围与真正搬走的数据对不上。
        int retentionDays = old.retentionDays();
        LocalDateTime cutoffTs = old.cutoffTs();
        if (req.retentionDays() != null) {
            if (req.retentionDays() <= 0) {
                throw new IllegalArgumentException("保留期必须为正数");
            }
            if (req.retentionDays() != old.retentionDays()) {
                retentionDays = req.retentionDays();
                changed.add("保留期（" + old.retentionDays() + " → " + retentionDays + " 天）");
                if (hasInFlightPlan(taskId)) {
                    // 当前还有未完成分片：这批分片的归档范围已按旧水位线固化。
                    // 此时改写水位线会让「已搬的和没搬的」范围错位
                    // （冷侧按分片圈定、热侧按水位线圈定 → 双向差集必然非零）。
                    // 因此水位线保持不动，新保留期从下一轮重新规划时生效。
                    notes.add("新保留期将在本轮分片全部完成后生效（当前水位线保持 "
                            + old.cutoffTs() + " 不变）");
                } else {
                    // 无在途计划：水位线是推导量，立即按新保留期重算，
                    // 让界面显示与下一轮执行一致。
                    cutoffTs = ArchiveEngine.cutoffOf(retentionDays);
                }
            }
        }
        if (req.cutoffTs() != null) {
            throw new IllegalArgumentException(
                    "水位线由保留期自动推导（执行时刻 − 保留期），不支持单独设置；"
                            + "请通过保留期天数控制归档范围");
        }

        // ── 结构性字段（仅未执行过的任务可改） ────────────────────────────
        String coldSchema = old.coldSchema();
        String coldTable = old.coldTable();
        String timeColumn = old.archiveTimeColumn();
        String pkColumn = old.pkColumn();
        ArchiveTask.PkType pkType = old.pkType();
        List<String> columns = old.columns();

        if (req.coldSchema() != null && !req.coldSchema().isBlank()
                && !req.coldSchema().equals(old.coldSchema())) {
            coldSchema = req.coldSchema();
            structural.add("冷表 Schema");
        }
        if (req.coldTable() != null && !req.coldTable().isBlank()
                && !req.coldTable().equals(old.coldTable())) {
            coldTable = req.coldTable();
            structural.add("冷表名");
        }
        if (req.archiveTimeColumn() != null && !req.archiveTimeColumn().isBlank()
                && !req.archiveTimeColumn().equals(old.archiveTimeColumn())) {
            timeColumn = req.archiveTimeColumn();
            structural.add("归档时间列");
        }
        if (req.pkColumn() != null && !req.pkColumn().isBlank()
                && !req.pkColumn().equals(old.pkColumn())) {
            pkColumn = req.pkColumn();
            structural.add("主键列");
        }
        if (req.pkType() != null && req.pkType() != old.pkType()) {
            pkType = req.pkType();
            structural.add("主键类型");
        }
        if (req.columns() != null && !req.columns().equals(old.columns())) {
            columns = req.columns();
            structural.add("归档列集合");
        }
        // 换了归档时间列时，自动把它纳入参与归档的列集合：
        // 冷侧校验要按该列圈定冷表行，列不在集合里 → 冷表该列恒为 NULL → 范围条件失效。
        // 编辑界面没有列选择器，若只报错会让用户无法调整时间列。
        if (timeColumn != null && !timeColumn.isBlank() && !columns.contains(timeColumn)) {
            columns = new ArrayList<>(columns);
            columns.add(timeColumn);
            changed.add("归档列集合（自动纳入归档时间列 " + timeColumn + "）");
        }
        requireTimeColumnArchived(timeColumn, columns);

        if (!structural.isEmpty()) {
            if (locked) {
                throw new IllegalArgumentException("任务已执行过（已搬移 " + old.movedRows() + " 行、"
                        + old.totalChunks() + " 个分片），以下结构性字段不可修改："
                        + String.join("、", structural) + "。如需调整请删除任务后重建。");
            }
            changed.addAll(structural);
        }

        ArchiveTask updated = old.toBuilder()
                .name(name)
                .chunkSize(chunkSize)
                .verifyMode(verifyMode)
                .verifySampleSize(sampleSize)
                .cron(cron)
                .deleteEnabled(deleteEnabled)
                .enabled(enabled)
                .retentionDays(retentionDays)
                .cutoffTs(cutoffTs)
                .coldSchema(coldSchema)
                .coldTable(coldTable)
                .archiveTimeColumn(timeColumn)
                .pkColumn(pkColumn)
                .pkType(pkType)
                .columns(columns)
                .updatedAt(Instant.now())
                .build();
        store.updateTask(updated);
        store.appendLog(taskId, null, "INFO", changed.isEmpty()
                ? "任务配置已保存（无字段变更）"
                : "任务配置已更新：" + String.join("、", changed));
        for (String note : notes) {
            store.appendLog(taskId, null, "WARN", note);
        }
        store.appendAudit(currentOperator(), "UPDATE_TASK", taskId,
                String.join("、", changed), true);
        return updated;
    }

    /**
     * 判断任务是否还有「在途计划」（未完成的分片）。
     *
     * <p>用于决定改保留期时能不能同步改水位线：
     * 有在途分片 → 水位线必须钉死在原值（分片范围已按它固化）；
     * 无在途分片 → 水位线可以自由重算。
     */
    private boolean hasInFlightPlan(String taskId) {
        return !store.listChunksByState(taskId, ArchiveChunk.State.PENDING).isEmpty()
                || !store.listChunksByState(taskId, ArchiveChunk.State.FAILED).isEmpty()
                || !store.listChunksByState(taskId, ArchiveChunk.State.RUNNING).isEmpty();
    }

    /**
     * 校验：归档时间列必须参与归档。
     *
     * <p>冷侧校验按时间窗圈定冷表行（见 {@code ChunkExecutor#buildColdWhere}）。
     * 若归档时间列不在参与归档的列里，冷表该列恒为 NULL，
     * 冷侧范围条件会恒不成立 → 差集必然非零，且报错信息与真实原因完全无关。
     * 与其等到执行时失败，不如在建任务时就说清楚。
     */
    private void requireTimeColumnArchived(String timeColumn, List<String> columns) {
        if (timeColumn == null || timeColumn.isBlank()) return;
        if (columns == null || columns.isEmpty()) return;   // 空列表 = 全部业务列
        if (!columns.contains(timeColumn)) {
            throw new IllegalArgumentException("归档时间列「" + timeColumn
                    + "」必须包含在参与归档的列中：冷表校验需要按该列圈定范围");
        }
    }

    /**
     * 判断任务的结构性字段是否已锁定。
     *
     * @return 锁定原因；返回 null 表示可以自由修改结构性字段
     */
    public String structuralLockReason(String taskId) {
        ArchiveTask t = store.findTask(taskId).orElse(null);
        if (t == null) return "任务不存在: " + taskId;
        if (t.state() == ArchiveTask.State.RUNNING) return "任务正在执行中，不能修改配置";
        boolean executed = t.movedRows() > 0 || t.deletedRows() > 0
                || t.totalChunks() > 0 || !store.listChunks(taskId).isEmpty();
        if (executed) {
            return "任务已执行过（已搬移 " + t.movedRows() + " 行、生成 " + t.totalChunks()
                    + " 个分片），冷表、归档时间列、主键等结构性字段不可修改；"
                    + "保留期可随时修改（下次执行按「执行时刻 − 保留期」重算水位线）。"
                    + "如需调整结构请删除任务后重建。";
        }
        return null;
    }

    /**
     * 删除任务。
     *
     * <p>只删除本地元数据（任务配置、分片记录、执行日志），<b>不触碰业务库</b>：
     * 热表数据不变，已归档到冷表的数据也不受影响，仍可正常查询。
     */
    public void deleteTask(String taskId) {
        ArchiveTask t = store.findTask(taskId)
                .orElseThrow(() -> new IllegalArgumentException("任务不存在: " + taskId));
        if (t.state() == ArchiveTask.State.RUNNING) {
            throw new IllegalArgumentException("任务正在执行中，不能删除：" + t.name());
        }
        store.deleteTask(taskId);
        store.appendAudit(currentOperator(), "DELETE_TASK", taskId,
                t.name() + " / " + t.hotSchema() + "." + t.hotTable(), true);
    }

    /** 立即执行任务。 */
    public ArchiveEngine.RunResult runTask(String taskId) {
        ArchiveTask task = store.findTask(taskId)
                .orElseThrow(() -> new IllegalArgumentException("任务不存在: " + taskId));
        DataSourceConfig ds = store.findDataSource(task.datasourceId())
                .orElseThrow(() -> new IllegalArgumentException("数据源不存在: " + task.datasourceId()));
        store.appendAudit(currentOperator(), "RUN_TASK", taskId, task.name(), true);
        return engine.run(task, ds);
    }

    /** 暂停任务：当前分片完成后停止调度。 */
    public void pauseTask(String taskId) {
        ArchiveTask task = store.findTask(taskId)
                .orElseThrow(() -> new IllegalArgumentException("任务不存在: " + taskId));
        store.updateTask(task.toBuilder()
                .state(ArchiveTask.State.PAUSED)
                .updatedAt(Instant.now())
                .build());
        store.appendLog(taskId, null, "WARN", "任务已被暂停，当前分片完成后停止");
        store.appendAudit(currentOperator(), "PAUSE_TASK", taskId, task.name(), true);
    }

    /** 续跑任务。 */
    public void resumeTask(String taskId) {
        ArchiveTask task = store.findTask(taskId)
                .orElseThrow(() -> new IllegalArgumentException("任务不存在: " + taskId));
        store.updateTask(task.toBuilder()
                .state(ArchiveTask.State.PENDING)
                .errorMsg(null)
                .updatedAt(Instant.now())
                .build());
        store.appendLog(taskId, null, "INFO", "任务已恢复");
        store.appendAudit(currentOperator(), "RESUME_TASK", taskId, task.name(), true);
    }

    /** 重置失败分片为待处理。 */
    public int retryFailedChunks(String taskId) {
        ArchiveTask task = store.findTask(taskId)
                .orElseThrow(() -> new IllegalArgumentException("任务不存在: " + taskId));
        List<ArchiveChunk> failed = store.listChunksByState(taskId, ArchiveChunk.State.FAILED);
        for (ArchiveChunk c : failed) {
            store.updateChunk(c.toBuilder()
                    .state(ArchiveChunk.State.PENDING)
                    .retryCount(c.retryCount() + 1)
                    .updatedAt(Instant.now())
                    .build());
        }
        store.updateTask(task.toBuilder()
                .state(ArchiveTask.State.PENDING)
                .errorMsg(null)
                .updatedAt(Instant.now())
                .build());
        store.appendLog(taskId, null, "INFO", "已重置失败分片 " + failed.size() + " 个");
        store.appendAudit(currentOperator(), "RETRY_FAILED", taskId,
                failed.size() + " 个分片", true);
        return failed.size();
    }

    /** 汇总看板数据。 */
    public Map<String, Object> overview() {
        Map<String, Object> m = new LinkedHashMap<>();
        List<ArchiveTask> tasks = store.listTasks();
        long running = tasks.stream().filter(t -> t.state() == ArchiveTask.State.RUNNING).count();
        long failed = tasks.stream().filter(t -> t.state() == ArchiveTask.State.FAILED).count();
        long movedToday = tasks.stream().mapToLong(ArchiveTask::movedRows).sum();
        long deletedToday = tasks.stream().mapToLong(ArchiveTask::deletedRows).sum();
        m.put("totalTasks", tasks.size());
        m.put("runningTasks", running);
        m.put("failedTasks", failed);
        m.put("movedRows", movedToday);
        m.put("deletedRows", deletedToday);
        m.put("dataSources", store.listDataSources().size());
        m.put("tasks", tasks.stream().map(this::taskBrief).toList());
        return m;
    }

    public Map<String, Object> taskBrief(ArchiveTask t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("taskId", t.taskId());
        m.put("name", t.name());
        m.put("hotTable", t.hotTable());
        m.put("coldTable", t.coldTable());
        m.put("state", t.state().name());
        m.put("totalChunks", t.totalChunks());
        m.put("doneChunks", t.doneChunks());
        m.put("movedRows", t.movedRows());
        m.put("deletedRows", t.deletedRows());
        m.put("errorMsg", t.errorMsg());
        m.put("updatedAt", t.updatedAt());
        m.put("cutoffTs", t.cutoffTs());
        m.put("retentionDays", t.retentionDays());
        return m;
    }

    /**
     * 预估分片计划（向导第 5 步）。
     *
     * <p>预览用的水位线必须与用户实际选的保留期一致，否则「预览显示 15 个分片」
     * 与「建完任务真正执行时的分片数」对不上，用户会以为归档范围算错了。
     * 因此 {@code retentionDays} 由向导第 4 步透传进来，水位线按
     * {@link ArchiveEngine#cutoffOf(int)} 推导。
     */
    public Map<String, Object> planPreview(String datasourceId, String schema, String table,
                                            String timeColumn, String pkColumn,
                                            ArchiveTask.PkType pkType, int chunkSize,
                                            Integer retentionDays) {
        Map<String, Object> result = new LinkedHashMap<>();
        DataSourceConfig ds = store.findDataSource(datasourceId)
                .orElseThrow(() -> new IllegalArgumentException("数据源不存在"));
        String sch = schema != null && !schema.isBlank() ? schema : ds.bizSchema();
        int days = retentionDays == null || retentionDays <= 0 ? 90 : retentionDays;
        LocalDateTime previewCutoff = ArchiveEngine.cutoffOf(days);
        try (Connection conn = engine.connect(ds)) {
            DbDialect dialect = engine.resolveDialect(ds, conn);
            TableMeta meta = dialect.inspect(conn, sch, table);
            ArchiveTask probe = ArchiveTask.builder()
                    .taskId("preview")
                    .name("preview")
                    .datasourceId(datasourceId)
                    .hotSchema(sch)
                    .hotTable(table)
                    .coldSchema(ds.coldSchema())
                    .coldTable(table)
                    .archiveTimeColumn(timeColumn)
                    .retentionDays(days)
                    .cutoffTs(previewCutoff)
                    .pkColumn(pkColumn)
                    .pkType(pkType == null ? ArchiveTask.PkType.NUMERIC : pkType)
                    .chunkSize(chunkSize <= 0 ? 20000 : chunkSize)
                    .build();
            ChunkPlanner planner = new ChunkPlanner();
            ChunkPlanner.Plan plan = planner.plan(conn, dialect, meta, probe);
            result.put("shardKeyType", plan.shardKeyType().name());
            result.put("totalChunks", plan.items().size());
            result.put("warning", plan.warning());
            result.put("retentionDays", days);
            result.put("cutoffTs", previewCutoff);
            result.put("primaryKeys", meta.primaryKeys());
            result.put("hasIndexOnTimeColumn", meta.hasIndexLeading(timeColumn));
            result.put("partitioned", meta.partitioned());
            result.put("columns", meta.businessColumns());
            // 归档时间列的类型信息：字符类型的时间列是「静默搬 0 行」的高发点，
            // 控制台需明确提示，避免用户选了错列却看不到任何异常
            TableMeta.ColumnMeta timeCol = timeColumn == null ? null : meta.column(timeColumn);
            result.put("timeColumnType", timeCol == null ? null : timeCol.typeName());
            result.put("timeColumnIsString", timeCol != null && timeCol.isString());
            result.put("timeColumnCandidates", timeColumnCandidates(meta));
        } catch (Exception e) {
            result.put("error", e.getMessage());
        }
        return result;
    }

    /** 列出所有可用于归档判定的时间类型列，供用户选列时参考。 */
    private List<String> timeColumnCandidates(TableMeta meta) {
        List<String> result = new ArrayList<>();
        for (TableMeta.ColumnMeta cm : meta.columns()) {
            if (cm.isTimestamp()) result.add(cm.name());
        }
        return result;
    }

    private String currentOperator() {
        return ThreadLocalOperator.get();
    }

    /** 创建任务请求。 */
    public record TaskCreateRequest(String name, String datasourceId, String hotSchema, String hotTable,
                                    String coldSchema, String coldTable, String archiveTimeColumn,
                                    int retentionDays, LocalDateTime cutoffTs, String pkColumn,
                                    ArchiveTask.PkType pkType, List<String> columns,
                                    ArchiveTask.ShardKeyType shardKeyType, int chunkSize,
                                    ArchiveTask.VerifyMode verifyMode, int verifySampleSize,
                                    String cron, boolean deleteEnabled, boolean enabled) {}

    /**
     * 更新任务请求（部分更新）。
     *
     * <p>全部使用包装类型：<b>null 表示「不修改该字段」</b>。
     * 若用原始 boolean，前端只想改名称时也会把 deleteEnabled 一起写成 false，
     * 属于误改 —— 这类「静默误改」必须从协议层杜绝。
     */
    public record TaskUpdateRequest(String name, Integer chunkSize, ArchiveTask.VerifyMode verifyMode,
                                    Integer verifySampleSize, String cron,
                                    Boolean deleteEnabled, Boolean enabled,
                                    Integer retentionDays, LocalDateTime cutoffTs,
                                    String coldSchema, String coldTable,
                                    String archiveTimeColumn, String pkColumn, ArchiveTask.PkType pkType,
                                    List<String> columns) {}
}
