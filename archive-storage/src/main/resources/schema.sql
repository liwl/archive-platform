-- 归档平台本地元数据库（SQLite）
-- 业务库零 DDL：所有元数据保存在本文件。

PRAGMA journal_mode=WAL;
PRAGMA foreign_keys=ON;

-- 数据源配置
CREATE TABLE IF NOT EXISTS datasource (
    id            TEXT PRIMARY KEY,
    name          TEXT NOT NULL,
    db_type       TEXT,
    jdbc_url      TEXT NOT NULL,
    username      TEXT,
    password_enc  TEXT,
    biz_schema    TEXT,
    cold_schema   TEXT DEFAULT 'ARC_COLD',
    dialect       TEXT,
    enabled       INTEGER NOT NULL DEFAULT 1,
    created_at    TEXT NOT NULL
);

-- 归档任务
CREATE TABLE IF NOT EXISTS task (
    task_id             TEXT PRIMARY KEY,
    name                TEXT NOT NULL,
    datasource_id       TEXT NOT NULL,
    hot_schema          TEXT,
    hot_table           TEXT NOT NULL,
    cold_schema         TEXT,
    cold_table          TEXT NOT NULL,
    archive_time_column TEXT NOT NULL,
    retention_days      INTEGER NOT NULL,
    cutoff_ts           TEXT NOT NULL,
    pk_column           TEXT,
    pk_type             TEXT DEFAULT 'NUMERIC',
    columns             TEXT,
    shard_key_type      TEXT DEFAULT 'AUTO',
    chunk_size          INTEGER DEFAULT 20000,
    verify_mode         TEXT DEFAULT 'SET_DIFF',
    verify_sample_size  INTEGER DEFAULT 100,
    cron                TEXT,
    delete_enabled      INTEGER NOT NULL DEFAULT 1,
    enabled             INTEGER NOT NULL DEFAULT 1,
    state               TEXT NOT NULL DEFAULT 'PENDING',
    total_chunks        INTEGER DEFAULT 0,
    done_chunks         INTEGER DEFAULT 0,
    moved_rows          INTEGER DEFAULT 0,
    deleted_rows        INTEGER DEFAULT 0,
    error_msg           TEXT,
    created_at          TEXT NOT NULL,
    updated_at          TEXT NOT NULL,
    started_at          TEXT,
    finished_at         TEXT
);
CREATE INDEX IF NOT EXISTS idx_task_state ON task(state);
CREATE INDEX IF NOT EXISTS idx_task_ds ON task(datasource_id);

-- 分片
CREATE TABLE IF NOT EXISTS chunk (
    task_id       TEXT NOT NULL,
    chunk_id      TEXT NOT NULL,
    shard_no      INTEGER NOT NULL,
    range_lo      TEXT,
    range_hi      TEXT,
    time_lo       TEXT,
    time_hi       TEXT,
    state         TEXT NOT NULL DEFAULT 'PENDING',
    row_count     INTEGER,
    checksum      TEXT,
    verify_result TEXT,
    retry_count   INTEGER DEFAULT 0,
    created_at    TEXT NOT NULL,
    updated_at    TEXT NOT NULL,
    PRIMARY KEY (task_id, chunk_id)
);
CREATE INDEX IF NOT EXISTS idx_chunk_state ON chunk(task_id, state);
CREATE INDEX IF NOT EXISTS idx_chunk_order ON chunk(task_id, shard_no);

-- 执行日志
CREATE TABLE IF NOT EXISTS log (
    log_id     TEXT PRIMARY KEY,
    task_id    TEXT,
    chunk_id   TEXT,
    level      TEXT NOT NULL,
    message    TEXT NOT NULL,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_log_task ON log(task_id, created_at);
CREATE INDEX IF NOT EXISTS idx_log_time ON log(created_at);

-- 操作审计
CREATE TABLE IF NOT EXISTS audit (
    audit_id   TEXT PRIMARY KEY,
    operator   TEXT NOT NULL,
    action     TEXT NOT NULL,
    target_id  TEXT,
    detail     TEXT,
    result     TEXT NOT NULL,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_audit_time ON audit(created_at);

-- 元数据缓存（表结构探测结果）
CREATE TABLE IF NOT EXISTS meta (
    cache_key  TEXT PRIMARY KEY,
    content    TEXT,
    updated_at TEXT NOT NULL
);

-- 一次性确认令牌（危险操作）
CREATE TABLE IF NOT EXISTS confirm_token (
    token      TEXT PRIMARY KEY,
    operator   TEXT NOT NULL,
    action     TEXT NOT NULL,
    target_id  TEXT,
    expires_at TEXT NOT NULL,
    used       INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_token_exp ON confirm_token(expires_at);
