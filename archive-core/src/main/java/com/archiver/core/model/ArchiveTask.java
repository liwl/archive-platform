package com.archiver.core.model;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 归档任务定义。
 *
 * <p><b>水位线语义（滚动）</b>：{@code cutoffTs} 是<b>推导量</b>，不是用户可独立设置的常量。
 * 保留期定义的是「相对执行时刻」的归档范围，每轮执行按
 * {@code 水位线 = 执行时刻 − 保留期} 重算并重新规划分片，
 * 因此 cron 定时任务能持续把「新变老」的数据搬进冷表。
 *
 * <p>唯一例外：<b>失败重试与断点续跑</b>期间沿用上一轮已固化的水位线，
 * 范围绝不漂移 —— 否则「已搬的和没搬的」对不上号，冷侧差集必然非零。
 */
public final class ArchiveTask {

    public enum State {
        PENDING, RUNNING, SUCCESS, FAILED, PAUSED
    }

    public enum ShardKeyType {
        /** 按时间窗口切分。 */
        TIME,
        /** 按主键区间切分。 */
        PK_RANGE,
        /** 自动探测。 */
        AUTO
    }

    public enum VerifyMode {
        /** 仅行数比对。 */
        COUNT,
        /** 双向集合差（推荐）。 */
        SET_DIFF,
        /** 抽样逐字段比对。 */
        SAMPLE
    }

    public enum PkType {
        NUMERIC, STRING
    }

    @JsonProperty("taskId")
    private final String taskId;
    @JsonProperty("name")
    private final String name;
    @JsonProperty("datasourceId")
    private final String datasourceId;
    @JsonProperty("hotSchema")
    private final String hotSchema;
    @JsonProperty("hotTable")
    private final String hotTable;
    @JsonProperty("coldSchema")
    private final String coldSchema;
    @JsonProperty("coldTable")
    private final String coldTable;
    @JsonProperty("archiveTimeColumn")
    private final String archiveTimeColumn;
    @JsonProperty("retentionDays")
    private final int retentionDays;
    @JsonProperty("cutoffTs")
    private final LocalDateTime cutoffTs;
    @JsonProperty("pkColumn")
    private final String pkColumn;
    @JsonProperty("pkType")
    private final PkType pkType;
    @JsonProperty("columns")
    private final List<String> columns;
    @JsonProperty("shardKeyType")
    private final ShardKeyType shardKeyType;
    @JsonProperty("chunkSize")
    private final int chunkSize;
    @JsonProperty("verifyMode")
    private final VerifyMode verifyMode;
    @JsonProperty("verifySampleSize")
    private final int verifySampleSize;
    @JsonProperty("cron")
    private final String cron;
    @JsonProperty("deleteEnabled")
    private final boolean deleteEnabled;
    @JsonProperty("enabled")
    private final boolean enabled;
    @JsonProperty("state")
    private final State state;
    @JsonProperty("totalChunks")
    private final int totalChunks;
    @JsonProperty("doneChunks")
    private final int doneChunks;
    @JsonProperty("movedRows")
    private final long movedRows;
    @JsonProperty("deletedRows")
    private final long deletedRows;
    @JsonProperty("errorMsg")
    private final String errorMsg;
    @JsonProperty("createdAt")
    private final Instant createdAt;
    @JsonProperty("updatedAt")
    private final Instant updatedAt;
    @JsonProperty("startedAt")
    private final Instant startedAt;
    @JsonProperty("finishedAt")
    private final Instant finishedAt;

    private ArchiveTask(Builder b) {
        this.taskId = b.taskId;
        this.name = b.name;
        this.datasourceId = b.datasourceId;
        this.hotSchema = b.hotSchema;
        this.hotTable = b.hotTable;
        this.coldSchema = b.coldSchema;
        this.coldTable = b.coldTable;
        this.archiveTimeColumn = b.archiveTimeColumn;
        this.retentionDays = b.retentionDays;
        this.cutoffTs = b.cutoffTs;
        this.pkColumn = b.pkColumn;
        this.pkType = b.pkType;
        this.columns = List.copyOf(b.columns);
        this.shardKeyType = b.shardKeyType;
        this.chunkSize = b.chunkSize;
        this.verifyMode = b.verifyMode;
        this.verifySampleSize = b.verifySampleSize;
        this.cron = b.cron;
        this.deleteEnabled = b.deleteEnabled;
        this.enabled = b.enabled;
        this.state = b.state;
        this.totalChunks = b.totalChunks;
        this.doneChunks = b.doneChunks;
        this.movedRows = b.movedRows;
        this.deletedRows = b.deletedRows;
        this.errorMsg = b.errorMsg;
        this.createdAt = b.createdAt;
        this.updatedAt = b.updatedAt;
        this.startedAt = b.startedAt;
        this.finishedAt = b.finishedAt;
    }

    public String taskId() { return taskId; }
    public String name() { return name; }
    public String datasourceId() { return datasourceId; }
    public String hotSchema() { return hotSchema; }
    public String hotTable() { return hotTable; }
    public String coldSchema() { return coldSchema; }
    public String coldTable() { return coldTable; }
    public String archiveTimeColumn() { return archiveTimeColumn; }
    public int retentionDays() { return retentionDays; }
    public LocalDateTime cutoffTs() { return cutoffTs; }
    public String pkColumn() { return pkColumn; }
    public PkType pkType() { return pkType; }
    public List<String> columns() { return columns; }
    public ShardKeyType shardKeyType() { return shardKeyType; }
    public int chunkSize() { return chunkSize; }
    public VerifyMode verifyMode() { return verifyMode; }
    public int verifySampleSize() { return verifySampleSize; }
    public String cron() { return cron; }
    public boolean deleteEnabled() { return deleteEnabled; }
    public boolean enabled() { return enabled; }
    public State state() { return state; }
    public int totalChunks() { return totalChunks; }
    public int doneChunks() { return doneChunks; }
    public long movedRows() { return movedRows; }
    public long deletedRows() { return deletedRows; }
    public String errorMsg() { return errorMsg; }
    public Instant createdAt() { return createdAt; }
    public Instant updatedAt() { return updatedAt; }
    public Instant startedAt() { return startedAt; }
    public Instant finishedAt() { return finishedAt; }

    public Builder toBuilder() {
        return new Builder()
                .taskId(taskId).name(name).datasourceId(datasourceId)
                .hotSchema(hotSchema).hotTable(hotTable)
                .coldSchema(coldSchema).coldTable(coldTable)
                .archiveTimeColumn(archiveTimeColumn).retentionDays(retentionDays)
                .cutoffTs(cutoffTs).pkColumn(pkColumn).pkType(pkType)
                .columns(columns).shardKeyType(shardKeyType).chunkSize(chunkSize)
                .verifyMode(verifyMode).verifySampleSize(verifySampleSize)
                .cron(cron).deleteEnabled(deleteEnabled).enabled(enabled)
                .state(state).totalChunks(totalChunks).doneChunks(doneChunks)
                .movedRows(movedRows).deletedRows(deletedRows).errorMsg(errorMsg)
                .createdAt(createdAt).updatedAt(updatedAt)
                .startedAt(startedAt).finishedAt(finishedAt);
    }

    public static Builder builder() { return new Builder(); }

    /** 任务定义构建器。 */
    public static final class Builder {
        private String taskId;
        private String name;
        private String datasourceId;
        private String hotSchema;
        private String hotTable;
        private String coldSchema;
        private String coldTable;
        private String archiveTimeColumn;
        private int retentionDays = 90;
        private LocalDateTime cutoffTs;
        private String pkColumn;
        private PkType pkType = PkType.NUMERIC;
        private List<String> columns = List.of();
        private ShardKeyType shardKeyType = ShardKeyType.AUTO;
        private int chunkSize = 20000;
        private VerifyMode verifyMode = VerifyMode.SET_DIFF;
        private int verifySampleSize = 100;
        private String cron;
        private boolean deleteEnabled = true;
        private boolean enabled = true;
        private State state = State.PENDING;
        private int totalChunks;
        private int doneChunks;
        private long movedRows;
        private long deletedRows;
        private String errorMsg;
        private Instant createdAt;
        private Instant updatedAt;
        private Instant startedAt;
        private Instant finishedAt;

        public Builder taskId(String v) { this.taskId = v; return this; }
        public Builder name(String v) { this.name = v; return this; }
        public Builder datasourceId(String v) { this.datasourceId = v; return this; }
        public Builder hotSchema(String v) { this.hotSchema = v; return this; }
        public Builder hotTable(String v) { this.hotTable = v; return this; }
        public Builder coldSchema(String v) { this.coldSchema = v; return this; }
        public Builder coldTable(String v) { this.coldTable = v; return this; }
        public Builder archiveTimeColumn(String v) { this.archiveTimeColumn = v; return this; }
        public Builder retentionDays(int v) { this.retentionDays = v; return this; }
        public Builder cutoffTs(LocalDateTime v) { this.cutoffTs = v; return this; }
        public Builder pkColumn(String v) { this.pkColumn = v; return this; }
        public Builder pkType(PkType v) { this.pkType = v; return this; }
        public Builder columns(List<String> v) { this.columns = v; return this; }
        public Builder shardKeyType(ShardKeyType v) { this.shardKeyType = v; return this; }
        public Builder chunkSize(int v) { this.chunkSize = v; return this; }
        public Builder verifyMode(VerifyMode v) { this.verifyMode = v; return this; }
        public Builder verifySampleSize(int v) { this.verifySampleSize = v; return this; }
        public Builder cron(String v) { this.cron = v; return this; }
        public Builder deleteEnabled(boolean v) { this.deleteEnabled = v; return this; }
        public Builder enabled(boolean v) { this.enabled = v; return this; }
        public Builder state(State v) { this.state = v; return this; }
        public Builder totalChunks(int v) { this.totalChunks = v; return this; }
        public Builder doneChunks(int v) { this.doneChunks = v; return this; }
        public Builder movedRows(long v) { this.movedRows = v; return this; }
        public Builder deletedRows(long v) { this.deletedRows = v; return this; }
        public Builder errorMsg(String v) { this.errorMsg = v; return this; }
        public Builder createdAt(Instant v) { this.createdAt = v; return this; }
        public Builder updatedAt(Instant v) { this.updatedAt = v; return this; }
        public Builder startedAt(Instant v) { this.startedAt = v; return this; }
        public Builder finishedAt(Instant v) { this.finishedAt = v; return this; }

        public ArchiveTask build() {
            if (taskId == null || taskId.isBlank()) throw new IllegalStateException("taskId 不能为空");
            if (hotTable == null || hotTable.isBlank()) throw new IllegalStateException("hotTable 不能为空");
            if (coldTable == null || coldTable.isBlank()) throw new IllegalStateException("coldTable 不能为空");
            if (archiveTimeColumn == null || archiveTimeColumn.isBlank()) throw new IllegalStateException("归档时间列不能为空");
            if (retentionDays <= 0) throw new IllegalStateException("保留期必须为正数: " + retentionDays);
            if (cutoffTs == null) throw new IllegalStateException("cutoffTs 不能为空");
            if (chunkSize <= 0) throw new IllegalStateException("chunkSize 必须为正数");
            return new ArchiveTask(this);
        }
    }
}
