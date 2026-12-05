package com.archiver.core.model;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.time.LocalDateTime;

/**
 * 分片（chunk）——搬迁的最小工作单元。
 *
 * <p>分片是断点续传的粒度。分片状态的推进与业务数据在同一事务外独立记录，
 * 依靠"复制 → 校验 → 删除"的操作顺序保证不变量（允许重复，不允许丢失）。
 */
public final class ArchiveChunk {

    public enum State {
        PENDING, RUNNING, DONE, FAILED
    }

    @JsonProperty("taskId")
    private final String taskId;
    @JsonProperty("chunkId")
    private final String chunkId;
    @JsonProperty("shardNo")
    private final int shardNo;
    /** 主键下界（含）。TIME 模式下为 null。 */
    @JsonProperty("rangeLo")
    private final String rangeLo;
    /** 主键上界（含）。TIME 模式下为 null。 */
    @JsonProperty("rangeHi")
    private final String rangeHi;
    /** 时间窗下界（含）。 */
    @JsonProperty("timeLo")
    private final LocalDateTime timeLo;
    /** 时间窗上界（不含）。 */
    @JsonProperty("timeHi")
    private final LocalDateTime timeHi;
    @JsonProperty("state")
    private final State state;
    @JsonProperty("rowCount")
    private final Long rowCount;
    @JsonProperty("checksum")
    private final String checksum;
    @JsonProperty("verifyResult")
    private final String verifyResult;
    @JsonProperty("retryCount")
    private final int retryCount;
    @JsonProperty("createdAt")
    private final Instant createdAt;
    @JsonProperty("updatedAt")
    private final Instant updatedAt;

    private ArchiveChunk(Builder b) {
        this.taskId = b.taskId;
        this.chunkId = b.chunkId;
        this.shardNo = b.shardNo;
        this.rangeLo = b.rangeLo;
        this.rangeHi = b.rangeHi;
        this.timeLo = b.timeLo;
        this.timeHi = b.timeHi;
        this.state = b.state;
        this.rowCount = b.rowCount;
        this.checksum = b.checksum;
        this.verifyResult = b.verifyResult;
        this.retryCount = b.retryCount;
        this.createdAt = b.createdAt;
        this.updatedAt = b.updatedAt;
    }

    public String taskId() { return taskId; }
    public String chunkId() { return chunkId; }
    public int shardNo() { return shardNo; }
    public String rangeLo() { return rangeLo; }
    public String rangeHi() { return rangeHi; }
    public LocalDateTime timeLo() { return timeLo; }
    public LocalDateTime timeHi() { return timeHi; }
    public State state() { return state; }
    public Long rowCount() { return rowCount; }
    public String checksum() { return checksum; }
    public String verifyResult() { return verifyResult; }
    public int retryCount() { return retryCount; }
    public Instant createdAt() { return createdAt; }
    public Instant updatedAt() { return updatedAt; }

    public Builder toBuilder() {
        return new Builder()
                .taskId(taskId).chunkId(chunkId).shardNo(shardNo)
                .rangeLo(rangeLo).rangeHi(rangeHi).timeLo(timeLo).timeHi(timeHi)
                .state(state).rowCount(rowCount).checksum(checksum).verifyResult(verifyResult)
                .retryCount(retryCount).createdAt(createdAt).updatedAt(updatedAt);
    }

    public static Builder builder() { return new Builder(); }

    public static final class Builder {
        private String taskId;
        private String chunkId;
        private int shardNo;
        private String rangeLo;
        private String rangeHi;
        private LocalDateTime timeLo;
        private LocalDateTime timeHi;
        private State state = State.PENDING;
        private Long rowCount;
        private String checksum;
        private String verifyResult;
        private int retryCount;
        private Instant createdAt;
        private Instant updatedAt;

        public Builder taskId(String v) { this.taskId = v; return this; }
        public Builder chunkId(String v) { this.chunkId = v; return this; }
        public Builder shardNo(int v) { this.shardNo = v; return this; }
        public Builder rangeLo(String v) { this.rangeLo = v; return this; }
        public Builder rangeHi(String v) { this.rangeHi = v; return this; }
        public Builder timeLo(LocalDateTime v) { this.timeLo = v; return this; }
        public Builder timeHi(LocalDateTime v) { this.timeHi = v; return this; }
        public Builder state(State v) { this.state = v; return this; }
        public Builder rowCount(Long v) { this.rowCount = v; return this; }
        public Builder checksum(String v) { this.checksum = v; return this; }
        public Builder verifyResult(String v) { this.verifyResult = v; return this; }
        public Builder retryCount(int v) { this.retryCount = v; return this; }
        public Builder createdAt(Instant v) { this.createdAt = v; return this; }
        public Builder updatedAt(Instant v) { this.updatedAt = v; return this; }

        public ArchiveChunk build() {
            if (taskId == null) throw new IllegalStateException("taskId 不能为空");
            if (chunkId == null) throw new IllegalStateException("chunkId 不能为空");
            return new ArchiveChunk(this);
        }
    }
}
