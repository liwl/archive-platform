package com.archiver.storage.sqlite;

import com.archiver.core.model.ArchiveChunk;
import com.archiver.core.model.ArchiveTask;
import com.archiver.core.model.DataSourceConfig;
import com.archiver.core.spi.ArchiveStore;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * SQLite 实现的归档元数据存储。
 *
 * <p><b>架构约束</b>：SQLite 是本地文件，只能被单实例独占。因此归档服务必须
 * <b>独立部署为单实例</b>，不能嵌入各业务应用（否则各实例的 SQLite 互不相通，
 * 任务状态不共享）。
 *
 * <p>数据源密码使用 AES-GCM 加密后落库，密钥来自环境变量或配置。
 */
public class SqliteArchiveStore implements ArchiveStore, AutoCloseable {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String jdbcUrl;
    private final byte[] secretKey;
    private volatile Connection connection;

    /** 日志 ID 的秒内序号状态（保证 ID 严格单调）。 */
    private long logIdSecond = -1L;
    private long logIdSeq = 0L;

    public SqliteArchiveStore(Path dbFile) {
        this(dbFile, null);
    }

    public SqliteArchiveStore(Path dbFile, String secretKeyBase64) {
        try {
            Files.createDirectories(dbFile.toAbsolutePath().getParent());
        } catch (IOException e) {
            throw new UncheckedIOException("创建归档数据库目录失败", e);
        }
        this.jdbcUrl = "jdbc:sqlite:" + dbFile.toAbsolutePath();
        this.secretKey = resolveKey(secretKeyBase64, dbFile.toAbsolutePath());
        init();
    }

    /**
     * 解析数据源密码的加密密钥。
     *
     * <p>优先使用显式配置的 {@code archiving.storage.secret-key}（生产环境应由
     * 环境变量 {@code ARCHIVING_STORAGE_SECRETKEY} 注入）。
     *
     * <p><b>未配置时必须把密钥持久化到元数据库旁的 key 文件</b>，
     * 否则服务一重启，库里所有数据源密码就永久解不开了。
     * 早期实现用的是进程级随机密钥，重启即丢失，表现为「连接时提示密码错误」，
     * 极难定位——本方法改为落盘复用，并把提示打到控制台。
     */
    private static byte[] resolveKey(String secretKeyBase64, Path dbFile) {
        if (secretKeyBase64 != null && !secretKeyBase64.isBlank()) {
            return Base64.getDecoder().decode(secretKeyBase64);
        }
        Path keyFile = keyFileOf(dbFile);
        try {
            if (Files.exists(keyFile)) {
                byte[] key = Base64.getDecoder().decode(Files.readString(keyFile, StandardCharsets.UTF_8).trim());
                if (key.length != 32) {
                    throw new IllegalStateException("密钥文件长度非法（应为 32 字节）: " + keyFile);
                }
                return key;
            }
            byte[] key = new byte[32];
            RANDOM.nextBytes(key);
            Files.writeString(keyFile, Base64.getEncoder().encodeToString(key), StandardCharsets.UTF_8);
            restrictPermissions(keyFile);
            System.out.println("[归档控制台] 未配置 archiving.storage.secret-key，"
                    + "已生成并复用数据源密码密钥文件: " + keyFile
                    + "（生产环境建议改用环境变量 ARCHIVING_STORAGE_SECRETKEY 注入，避免密钥落盘）");
            return key;
        } catch (IOException e) {
            throw new UncheckedIOException("读写数据源密码密钥文件失败: " + keyFile, e);
        }
    }

    /** 密钥文件与元数据库同目录同名加 .key 后缀。 */
    private static Path keyFileOf(Path dbFile) {
        Path parent = dbFile.getParent();
        String name = dbFile.getFileName().toString() + ".key";
        return parent == null ? Path.of(name) : parent.resolve(name);
    }

    /** 尽量把密钥文件权限收紧为「仅当前用户可读写」。 */
    private static void restrictPermissions(Path keyFile) {
        try {
            java.util.Set<java.nio.file.attribute.PosixFilePermission> perms =
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------");
            Files.setPosixFilePermissions(keyFile, perms);
        } catch (Exception ignored) {
            // Windows 等不支持 POSIX 权限的平台忽略
        }
    }

    private void init() {
        try {
            connection = DriverManager.getConnection(jdbcUrl);
            connection.setAutoCommit(true);
            try (Statement st = connection.createStatement()) {
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA foreign_keys=ON");
                st.execute("PRAGMA busy_timeout=10000");
            }
            applySchema();
        } catch (SQLException e) {
            throw new IllegalStateException("初始化归档数据库失败: " + jdbcUrl, e);
        }
    }

    private void applySchema() throws SQLException {
        try (InputStream in = SqliteArchiveStore.class.getResourceAsStream("/schema.sql")) {
            if (in == null) {
                throw new IllegalStateException("找不到 schema.sql");
            }
            String ddl = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            try (Statement st = connection.createStatement()) {
                for (String raw : ddl.split(";")) {
                    // 注释行要先剥离：schema.sql 的每条 DDL 前面都带注释，
                    // 若因「以 -- 开头」而整段跳过，建表语句将永远不会执行
                    String s = stripComments(raw);
                    if (s.isEmpty()) continue;
                    try {
                        st.execute(s);
                    } catch (SQLException e) {
                        // PRAGMA 语句在事务内可能失败，忽略非致命错误
                        String msg = e.getMessage() == null ? "" : e.getMessage();
                        if (!msg.contains("not allowed") && !msg.contains("locked")) {
                            throw e;
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("读取 schema.sql 失败", e);
        }
    }

    /** 去掉整行注释（{@code --} 开头）与空行。 */
    private static String stripComments(String sql) {
        StringBuilder sb = new StringBuilder();
        for (String line : sql.split("\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("--")) continue;
            sb.append(line).append('\n');
        }
        return sb.toString().trim();
    }

    private synchronized Connection conn() throws SQLException {
        if (connection == null || connection.isClosed()) {
            init();
        }
        return connection;
    }

    @Override
    public void close() {
        try {
            Connection c = connection;
            if (c != null && !c.isClosed()) c.close();
        } catch (SQLException ignored) {
            // 关闭失败无需处理
        }
    }

    // ── 时间工具 ───────────────────────────────────────────────────────────

    private static String fmt(Instant i) {
        return i == null ? null : TS.format(LocalDateTime.ofInstant(i, java.time.ZoneId.systemDefault()));
    }

    /**
     * 解析时间戳。
     *
     * <p>写入用的是 {@code yyyy-MM-dd HH:mm:ss}（见 {@link #fmt}），
     * 因此读取必须用同一格式解析；这里同时兼容 ISO-8601 形态，
     * 避免历史数据或外部写入的 ISO 字符串导致读取失败。
     */
    private static Instant parse(String s) {
        if (s == null || s.isBlank()) return null;
        String t = s.trim();
        try {
            return LocalDateTime.parse(t, TS)
                    .atZone(java.time.ZoneId.systemDefault()).toInstant();
        } catch (java.time.format.DateTimeParseException ignored) {
            // 继续尝试 ISO-8601
        }
        try {
            return Instant.parse(t);
        } catch (java.time.format.DateTimeParseException ignored) {
            return null;
        }
    }

    private static String fmtLdt(LocalDateTime t) {
        return t == null ? null : TS.format(t);
    }

    private static LocalDateTime parseLdt(String s) {
        return s == null || s.isBlank() ? null : LocalDateTime.parse(s, TS);
    }

    private static String fmtTs(java.sql.Timestamp ts) {
        return ts == null ? null : TS.format(ts.toLocalDateTime());
    }

    // ── 任务 ───────────────────────────────────────────────────────────────

    @Override
    public void saveTask(ArchiveTask task) {
        // 占位符按列数生成：手写容易多写少写，且不报错直到执行时才炸
        String sql = "INSERT INTO task (task_id,name,datasource_id,hot_schema,hot_table,cold_schema,cold_table,"
                + "archive_time_column,retention_days,cutoff_ts,pk_column,pk_type,columns,shard_key_type,"
                + "chunk_size,verify_mode,verify_sample_size,cron,delete_enabled,enabled,state,total_chunks,"
                + "done_chunks,moved_rows,deleted_rows,error_msg,created_at,updated_at,started_at,finished_at) "
                + "VALUES (" + placeholders(30) + ")";
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            int i = 1;
            ps.setString(i++, task.taskId());
            ps.setString(i++, task.name());
            ps.setString(i++, task.datasourceId());
            ps.setString(i++, task.hotSchema());
            ps.setString(i++, task.hotTable());
            ps.setString(i++, task.coldSchema());
            ps.setString(i++, task.coldTable());
            ps.setString(i++, task.archiveTimeColumn());
            ps.setInt(i++, task.retentionDays());
            ps.setString(i++, fmtLdt(task.cutoffTs()));
            ps.setString(i++, task.pkColumn());
            ps.setString(i++, task.pkType().name());
            ps.setString(i++, String.join(",", task.columns()));
            ps.setString(i++, task.shardKeyType().name());
            ps.setInt(i++, task.chunkSize());
            ps.setString(i++, task.verifyMode().name());
            ps.setInt(i++, task.verifySampleSize());
            ps.setString(i++, task.cron());
            ps.setInt(i++, task.deleteEnabled() ? 1 : 0);
            ps.setInt(i++, task.enabled() ? 1 : 0);
            ps.setString(i++, task.state().name());
            ps.setInt(i++, task.totalChunks());
            ps.setInt(i++, task.doneChunks());
            ps.setLong(i++, task.movedRows());
            ps.setLong(i++, task.deletedRows());
            ps.setString(i++, task.errorMsg());
            ps.setString(i++, fmt(task.createdAt()));
            ps.setString(i++, fmt(task.updatedAt()));
            ps.setString(i++, fmt(task.startedAt()));
            ps.setString(i++, fmt(task.finishedAt()));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("保存任务失败: " + task.taskId(), e);
        }
    }

    @Override
    public void updateTask(ArchiveTask task) {
        String sql = "UPDATE task SET name=?,datasource_id=?,hot_schema=?,hot_table=?,cold_schema=?,cold_table=?,"
                + "archive_time_column=?,retention_days=?,cutoff_ts=?,pk_column=?,pk_type=?,columns=?,"
                + "shard_key_type=?,chunk_size=?,verify_mode=?,verify_sample_size=?,cron=?,delete_enabled=?,"
                + "enabled=?,state=?,total_chunks=?,done_chunks=?,moved_rows=?,deleted_rows=?,error_msg=?,"
                + "updated_at=?,started_at=?,finished_at=? WHERE task_id=?";
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            int i = 1;
            ps.setString(i++, task.name());
            ps.setString(i++, task.datasourceId());
            ps.setString(i++, task.hotSchema());
            ps.setString(i++, task.hotTable());
            ps.setString(i++, task.coldSchema());
            ps.setString(i++, task.coldTable());
            ps.setString(i++, task.archiveTimeColumn());
            ps.setInt(i++, task.retentionDays());
            ps.setString(i++, fmtLdt(task.cutoffTs()));
            ps.setString(i++, task.pkColumn());
            ps.setString(i++, task.pkType().name());
            ps.setString(i++, String.join(",", task.columns()));
            ps.setString(i++, task.shardKeyType().name());
            ps.setInt(i++, task.chunkSize());
            ps.setString(i++, task.verifyMode().name());
            ps.setInt(i++, task.verifySampleSize());
            ps.setString(i++, task.cron());
            ps.setInt(i++, task.deleteEnabled() ? 1 : 0);
            ps.setInt(i++, task.enabled() ? 1 : 0);
            ps.setString(i++, task.state().name());
            ps.setInt(i++, task.totalChunks());
            ps.setInt(i++, task.doneChunks());
            ps.setLong(i++, task.movedRows());
            ps.setLong(i++, task.deletedRows());
            ps.setString(i++, task.errorMsg());
            ps.setString(i++, fmt(task.updatedAt()));
            ps.setString(i++, fmt(task.startedAt()));
            ps.setString(i++, fmt(task.finishedAt()));
            ps.setString(i, task.taskId());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("更新任务失败: " + task.taskId(), e);
        }
    }

    @Override
    public Optional<ArchiveTask> findTask(String taskId) {
        try (PreparedStatement ps = conn().prepareStatement("SELECT * FROM task WHERE task_id=?")) {
            ps.setString(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapTask(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询任务失败: " + taskId, e);
        }
    }

    @Override
    public List<ArchiveTask> listTasks() {
        List<ArchiveTask> result = new ArrayList<>();
        try (PreparedStatement ps = conn().prepareStatement(
                "SELECT * FROM task ORDER BY updated_at DESC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) result.add(mapTask(rs));
        } catch (SQLException e) {
            throw new IllegalStateException("列举任务失败", e);
        }
        return result;
    }

    @Override
    public List<ArchiveTask> listTasksByState(ArchiveTask.State state) {
        List<ArchiveTask> result = new ArrayList<>();
        try (PreparedStatement ps = conn().prepareStatement(
                "SELECT * FROM task WHERE state=? ORDER BY updated_at DESC")) {
            ps.setString(1, state.name());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(mapTask(rs));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("列举任务失败", e);
        }
        return result;
    }

    /**
     * 删除任务及其附属元数据（分片、执行日志）。
     *
     * <p>只删除本地 SQLite 元数据，<b>不触碰业务库</b>：热表数据不变，
     * 已归档到冷表的数据也不受影响。
     *
     * <p>级联清理分片与日志，避免留下孤儿记录（否则列表页会出现
     * 「分片数对不上」的残留统计）。整个删除在一个事务里完成：
     * 三张表要么都删成功，要么都不删。
     *
     * <p>使用独立连接执行事务：主连接是共享的，若在其上关闭自动提交，
     * 其他线程的写入会被卷入本次事务。
     */
    @Override
    public synchronized void deleteTask(String taskId) {
        try (Connection c = DriverManager.getConnection(jdbcUrl)) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("PRAGMA busy_timeout=10000");
            }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM chunk WHERE task_id=?")) {
                ps.setString(1, taskId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM log WHERE task_id=?")) {
                ps.setString(1, taskId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM task WHERE task_id=?")) {
                ps.setString(1, taskId);
                ps.executeUpdate();
            }
            c.commit();
        } catch (SQLException e) {
            throw new IllegalStateException("删除任务失败: " + taskId, e);
        }
    }

    private ArchiveTask mapTask(ResultSet rs) throws SQLException {
        return ArchiveTask.builder()
                .taskId(rs.getString("task_id"))
                .name(rs.getString("name"))
                .datasourceId(rs.getString("datasource_id"))
                .hotSchema(rs.getString("hot_schema"))
                .hotTable(rs.getString("hot_table"))
                .coldSchema(rs.getString("cold_schema"))
                .coldTable(rs.getString("cold_table"))
                .archiveTimeColumn(rs.getString("archive_time_column"))
                .retentionDays(rs.getInt("retention_days"))
                .cutoffTs(parseLdt(rs.getString("cutoff_ts")))
                .pkColumn(rs.getString("pk_column"))
                .pkType(ArchiveTask.PkType.valueOf(str(rs.getString("pk_type"), "NUMERIC")))
                .columns(splitCsv(rs.getString("columns")))
                .shardKeyType(ArchiveTask.ShardKeyType.valueOf(str(rs.getString("shard_key_type"), "AUTO")))
                .chunkSize(rs.getInt("chunk_size"))
                .verifyMode(ArchiveTask.VerifyMode.valueOf(str(rs.getString("verify_mode"), "SET_DIFF")))
                .verifySampleSize(rs.getInt("verify_sample_size"))
                .cron(rs.getString("cron"))
                .deleteEnabled(rs.getInt("delete_enabled") != 0)
                .enabled(rs.getInt("enabled") != 0)
                .state(ArchiveTask.State.valueOf(str(rs.getString("state"), "PENDING")))
                .totalChunks(rs.getInt("total_chunks"))
                .doneChunks(rs.getInt("done_chunks"))
                .movedRows(rs.getLong("moved_rows"))
                .deletedRows(rs.getLong("deleted_rows"))
                .errorMsg(rs.getString("error_msg"))
                .createdAt(parse(rs.getString("created_at")))
                .updatedAt(parse(rs.getString("updated_at")))
                .startedAt(parse(rs.getString("started_at")))
                .finishedAt(parse(rs.getString("finished_at")))
                .build();
    }

    // ── 任务锁 ─────────────────────────────────────────────────────────────

    @Override
    public synchronized boolean tryLockTask(String taskId, long staleMillis) {
        // 单实例独占 SQLite，锁的主要作用是防止同进程内并发执行同一任务。
        // RUNNING 且已超时的任务视为僵尸锁：进程崩溃后没人 release，若不在这里
        // 原子回收，调度器将永远跳过该任务。
        String threshold = fmt(Instant.now().minusMillis(staleMillis));
        try (PreparedStatement ps = conn().prepareStatement(
                "UPDATE task SET state='RUNNING', updated_at=? WHERE task_id=? "
                        + "AND (state<>'RUNNING' OR updated_at < ?)")) {
            ps.setString(1, fmt(Instant.now()));
            ps.setString(2, taskId);
            ps.setString(3, threshold);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IllegalStateException("获取任务锁失败: " + taskId, e);
        }
    }

    @Override
    public void releaseTaskLock(String taskId) {
        // 任务状态在引擎中另行更新，此处无需额外操作
    }

    @Override
    public boolean isTaskLockStale(String taskId, long staleMillis) {
        Optional<ArchiveTask> t = findTask(taskId);
        if (t.isEmpty()) return false;
        Instant updated = t.get().updatedAt();
        if (updated == null) return true;
        return updated.plusMillis(staleMillis).isBefore(Instant.now());
    }

    // ── 分片 ───────────────────────────────────────────────────────────────

    @Override
    public void saveChunks(List<ArchiveChunk> chunks) {
        String sql = "INSERT OR REPLACE INTO chunk (task_id,chunk_id,shard_no,range_lo,range_hi,"
                + "time_lo,time_hi,state,row_count,checksum,verify_result,retry_count,created_at,updated_at) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            for (ArchiveChunk c : chunks) {
                int i = 1;
                ps.setString(i++, c.taskId());
                ps.setString(i++, c.chunkId());
                ps.setInt(i++, c.shardNo());
                ps.setString(i++, c.rangeLo());
                ps.setString(i++, c.rangeHi());
                ps.setString(i++, fmtLdt(c.timeLo()));
                ps.setString(i++, fmtLdt(c.timeHi()));
                ps.setString(i++, c.state().name());
                if (c.rowCount() == null) ps.setObject(i++, null); else ps.setLong(i++, c.rowCount());
                ps.setString(i++, c.checksum());
                ps.setString(i++, c.verifyResult());
                ps.setInt(i++, c.retryCount());
                ps.setString(i++, fmt(c.createdAt()));
                ps.setString(i++, fmt(c.updatedAt()));
                ps.addBatch();
            }
            ps.executeBatch();
        } catch (SQLException e) {
            throw new IllegalStateException("保存分片失败", e);
        }
    }

    @Override
    public void updateChunk(ArchiveChunk chunk) {
        String sql = "UPDATE chunk SET state=?,row_count=?,checksum=?,verify_result=?,retry_count=?,"
                + "updated_at=? WHERE task_id=? AND chunk_id=?";
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            int i = 1;
            ps.setString(i++, chunk.state().name());
            if (chunk.rowCount() == null) ps.setObject(i++, null); else ps.setLong(i++, chunk.rowCount());
            ps.setString(i++, chunk.checksum());
            ps.setString(i++, chunk.verifyResult());
            ps.setInt(i++, chunk.retryCount());
            ps.setString(i++, fmt(Instant.now()));
            ps.setString(i++, chunk.taskId());
            ps.setString(i, chunk.chunkId());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("更新分片失败: " + chunk.chunkId(), e);
        }
    }

    @Override
    public Optional<ArchiveChunk> findChunk(String taskId, String chunkId) {
        try (PreparedStatement ps = conn().prepareStatement(
                "SELECT * FROM chunk WHERE task_id=? AND chunk_id=?")) {
            ps.setString(1, taskId);
            ps.setString(2, chunkId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapChunk(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询分片失败", e);
        }
    }

    @Override
    public List<ArchiveChunk> listChunks(String taskId) {
        List<ArchiveChunk> result = new ArrayList<>();
        try (PreparedStatement ps = conn().prepareStatement(
                "SELECT * FROM chunk WHERE task_id=? ORDER BY shard_no")) {
            ps.setString(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(mapChunk(rs));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("列举分片失败", e);
        }
        return result;
    }

    @Override
    public List<ArchiveChunk> listChunksByState(String taskId, ArchiveChunk.State state) {
        List<ArchiveChunk> result = new ArrayList<>();
        try (PreparedStatement ps = conn().prepareStatement(
                "SELECT * FROM chunk WHERE task_id=? AND state=? ORDER BY shard_no")) {
            ps.setString(1, taskId);
            ps.setString(2, state.name());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(mapChunk(rs));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("列举分片失败", e);
        }
        return result;
    }

    @Override
    public int resetStaleChunks(String taskId, long staleMillis) {
        try (PreparedStatement ps = conn().prepareStatement(
                "UPDATE chunk SET state='PENDING', updated_at=? WHERE task_id=? AND state='RUNNING' "
                + "AND updated_at < ?")) {
            String threshold = fmt(Instant.now().minusMillis(staleMillis));
            ps.setString(1, fmt(Instant.now()));
            ps.setString(2, taskId);
            ps.setString(3, threshold);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("重置僵死分片失败", e);
        }
    }

    @Override
    public int deleteChunks(String taskId) {
        try (PreparedStatement ps = conn().prepareStatement("DELETE FROM chunk WHERE task_id=?")) {
            ps.setString(1, taskId);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("删除分片失败: " + taskId, e);
        }
    }

    private ArchiveChunk mapChunk(ResultSet rs) throws SQLException {
        long rowCount = rs.getLong("row_count");
        return ArchiveChunk.builder()
                .taskId(rs.getString("task_id"))
                .chunkId(rs.getString("chunk_id"))
                .shardNo(rs.getInt("shard_no"))
                .rangeLo(rs.getString("range_lo"))
                .rangeHi(rs.getString("range_hi"))
                .timeLo(parseLdt(rs.getString("time_lo")))
                .timeHi(parseLdt(rs.getString("time_hi")))
                .state(ArchiveChunk.State.valueOf(str(rs.getString("state"), "PENDING")))
                .rowCount(rs.wasNull() ? null : rowCount)
                .checksum(rs.getString("checksum"))
                .verifyResult(rs.getString("verify_result"))
                .retryCount(rs.getInt("retry_count"))
                .createdAt(parse(rs.getString("created_at")))
                .updatedAt(parse(rs.getString("updated_at")))
                .build();
    }

    // ── 日志 ───────────────────────────────────────────────────────────────

    @Override
    public void appendLog(String taskId, String chunkId, String level, String message) {
        String sql = "INSERT INTO log (log_id,task_id,chunk_id,level,message,created_at) VALUES (?,?,?,?,?,?)";
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            ps.setString(1, newSeqId());
            ps.setString(2, taskId);
            ps.setString(3, chunkId);
            ps.setString(4, level);
            ps.setString(5, message);
            ps.setString(6, fmt(Instant.now()));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("写日志失败", e);
        }
    }

    @Override
    public List<LogEntry> queryLogs(String taskId, String level, String keyword, int limit, int offset) {
        StringBuilder sql = new StringBuilder("SELECT * FROM log WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (taskId != null && !taskId.isBlank()) { sql.append(" AND task_id=?"); args.add(taskId); }
        if (level != null && !level.isBlank()) { sql.append(" AND level=?"); args.add(level); }
        if (keyword != null && !keyword.isBlank()) {
            sql.append(" AND message LIKE ?");
            args.add("%" + keyword + "%");
        }
        sql.append(" ORDER BY created_at DESC, log_id DESC LIMIT ? OFFSET ?");
        args.add(Math.max(1, limit));
        args.add(Math.max(0, offset));

        List<LogEntry> result = new ArrayList<>();
        try (PreparedStatement ps = conn().prepareStatement(sql.toString())) {
            for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(mapLog(rs));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询日志失败", e);
        }
        return result;
    }

    @Override
    public long countLogs(String taskId, String level, String keyword) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM log WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (taskId != null && !taskId.isBlank()) { sql.append(" AND task_id=?"); args.add(taskId); }
        if (level != null && !level.isBlank()) { sql.append(" AND level=?"); args.add(level); }
        if (keyword != null && !keyword.isBlank()) {
            sql.append(" AND message LIKE ?");
            args.add("%" + keyword + "%");
        }
        try (PreparedStatement ps = conn().prepareStatement(sql.toString())) {
            for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("统计日志失败", e);
        }
    }

    @Override
    public int purgeLogs(int retentionDays) {
        String threshold = fmtLdt(LocalDateTime.now().minusDays(Math.max(1, retentionDays)));
        try (PreparedStatement ps = conn().prepareStatement("DELETE FROM log WHERE created_at < ?")) {
            ps.setString(1, threshold);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("清理日志失败", e);
        }
    }

    @Override
    public String latestLogId() {
        try (PreparedStatement ps = conn().prepareStatement(
                "SELECT log_id FROM log ORDER BY created_at DESC, log_id DESC LIMIT 1");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getString(1) : "";
        } catch (SQLException e) {
            throw new IllegalStateException("查询最新日志失败", e);
        }
    }

    @Override
    public List<LogEntry> logsAfter(String sinceId, String taskId, int limit) {
        StringBuilder sql = new StringBuilder("SELECT * FROM log WHERE log_id > ?");
        List<Object> args = new ArrayList<>();
        args.add(sinceId == null ? "" : sinceId);
        if (taskId != null && !taskId.isBlank()) { sql.append(" AND task_id=?"); args.add(taskId); }
        sql.append(" ORDER BY created_at ASC, log_id ASC LIMIT ?");
        args.add(Math.max(1, limit));

        List<LogEntry> result = new ArrayList<>();
        try (PreparedStatement ps = conn().prepareStatement(sql.toString())) {
            for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(mapLog(rs));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("增量查询日志失败", e);
        }
        return result;
    }

    private LogEntry mapLog(ResultSet rs) throws SQLException {
        return new LogEntry(rs.getString("log_id"), rs.getString("task_id"), rs.getString("chunk_id"),
                rs.getString("level"), rs.getString("message"), rs.getString("created_at"));
    }

    // ── 审计 ───────────────────────────────────────────────────────────────

    @Override
    public void appendAudit(String operator, String action, String targetId, String detail, boolean success) {
        String sql = "INSERT INTO audit (audit_id,operator,action,target_id,detail,result,created_at) "
                + "VALUES (?,?,?,?,?,?,?)";
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            ps.setString(1, newSeqId());
            ps.setString(2, operator);
            ps.setString(3, action);
            ps.setString(4, targetId);
            ps.setString(5, detail);
            ps.setString(6, success ? "SUCCESS" : "FAILED");
            ps.setString(7, fmt(Instant.now()));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("写审计失败", e);
        }
    }

    @Override
    public List<AuditEntry> listAudits(int limit) {
        List<AuditEntry> result = new ArrayList<>();
        try (PreparedStatement ps = conn().prepareStatement(
                "SELECT * FROM audit ORDER BY created_at DESC, audit_id DESC LIMIT ?")) {
            ps.setInt(1, Math.max(1, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(new AuditEntry(rs.getString("audit_id"), rs.getString("operator"),
                            rs.getString("action"), rs.getString("target_id"), rs.getString("detail"),
                            rs.getString("result"), rs.getString("created_at")));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询审计失败", e);
        }
        return result;
    }

    // ── 数据源 ─────────────────────────────────────────────────────────────

    /** 保存或更新数据源配置。 */
    public void saveDataSource(DataSourceConfig ds) {
        // 脱敏占位符绝不能当成真密码写库：一旦写进去，后续所有连接都会拿它去认证，
        // 表现为「密码错误」，而真实密码其实从没被保存
        if (DataSourceConfig.MASK.equals(ds.password())) {
            throw new IllegalArgumentException(
                    "密码不能是脱敏占位符 " + DataSourceConfig.MASK + "，请填写真实密码");
        }
        String sql = "INSERT INTO datasource (id,name,db_type,jdbc_url,username,password_enc,"
                + "biz_schema,cold_schema,dialect,enabled,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?) "
                + "ON CONFLICT(id) DO UPDATE SET name=excluded.name, db_type=excluded.db_type, "
                + "jdbc_url=excluded.jdbc_url, username=excluded.username, "
                + "password_enc=excluded.password_enc, biz_schema=excluded.biz_schema, "
                + "cold_schema=excluded.cold_schema, enabled=excluded.enabled";
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            int i = 1;
            ps.setString(i++, ds.id());
            ps.setString(i++, ds.name());
            ps.setString(i++, ds.dbType());
            ps.setString(i++, ds.jdbcUrl());
            ps.setString(i++, ds.username());
            ps.setString(i++, encrypt(ds.password()));
            ps.setString(i++, ds.bizSchema());
            ps.setString(i++, ds.coldSchema());
            ps.setString(i++, ds.dbType());
            ps.setInt(i++, ds.enabled() ? 1 : 0);
            ps.setString(i, fmt(ds.createdAt() == null ? Instant.now() : ds.createdAt()));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("保存数据源失败: " + ds.id(), e);
        }
    }

    /**
     * 列出数据源（密码已脱敏）。
     *
     * <p>这里<b>不返回真实密码</b>：控制台列表只需要展示，且某个数据源的密码
     * 因密钥不匹配解不开时，不应让整个列表接口 500。
     * 无法解密的条目标记 {@code passwordReadable=false}，由界面提示重新录入。
     */
    public List<DataSourceConfig> listDataSources() {
        List<DataSourceConfig> result = new ArrayList<>();
        try (PreparedStatement ps = conn().prepareStatement("SELECT * FROM datasource ORDER BY created_at");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String enc = rs.getString("password_enc");
                boolean hasPassword = enc != null && !enc.isEmpty();
                boolean readable = true;
                if (hasPassword) {
                    try {
                        decrypt(enc);
                    } catch (SecretKeyMismatchException e) {
                        readable = false;
                    }
                }
                result.add(new DataSourceConfig(
                        rs.getString("id"), rs.getString("name"), rs.getString("db_type"),
                        rs.getString("jdbc_url"), rs.getString("username"),
                        hasPassword ? DataSourceConfig.MASK : "", readable,
                        rs.getString("biz_schema"), rs.getString("cold_schema"),
                        rs.getInt("enabled") != 0, parse(rs.getString("created_at"))));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("列举数据源失败", e);
        }
        return result;
    }

    public Optional<DataSourceConfig> findDataSource(String id) {
        try (PreparedStatement ps = conn().prepareStatement("SELECT * FROM datasource WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                return Optional.of(new DataSourceConfig(
                        rs.getString("id"), rs.getString("name"), rs.getString("db_type"),
                        rs.getString("jdbc_url"), rs.getString("username"),
                        decrypt(rs.getString("password_enc")), rs.getString("biz_schema"),
                        rs.getString("cold_schema"), rs.getInt("enabled") != 0,
                        parse(rs.getString("created_at"))));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询数据源失败", e);
        }
    }

    public void deleteDataSource(String id) {
        try (PreparedStatement ps = conn().prepareStatement("DELETE FROM datasource WHERE id=?")) {
            ps.setString(1, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("删除数据源失败: " + id, e);
        }
    }

    // ── 确认令牌 ───────────────────────────────────────────────────────────

    /** 生成一次性确认令牌。 */
    public String createConfirmToken(String operator, String action, String targetId, int ttlSeconds) {
        String token = UUID.randomUUID().toString().replace("-", "");
        try (PreparedStatement ps = conn().prepareStatement(
                "INSERT INTO confirm_token (token,operator,action,target_id,expires_at,used) "
                + "VALUES (?,?,?,?,?,0)")) {
            ps.setString(1, token);
            ps.setString(2, operator);
            ps.setString(3, action);
            ps.setString(4, targetId);
            ps.setString(5, fmt(Instant.now().plusSeconds(ttlSeconds)));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("生成确认令牌失败", e);
        }
        return token;
    }

    /** 校验并消费令牌。有效返回 true。 */
    public synchronized boolean consumeConfirmToken(String token, String operator, String action, String targetId) {
        try (PreparedStatement ps = conn().prepareStatement(
                "SELECT * FROM confirm_token WHERE token=?")) {
            ps.setString(1, token);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return false;
                if (rs.getInt("used") != 0) return false;
                String expires = rs.getString("expires_at");
                if (expires == null || parseLdt(expires).isBefore(LocalDateTime.now())) return false;
                if (!rs.getString("operator").equals(operator)) return false;
                if (!rs.getString("action").equals(action)) return false;
                if (targetId != null && rs.getString("target_id") != null
                        && !rs.getString("target_id").equals(targetId)) return false;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("校验确认令牌失败", e);
        }
        try (PreparedStatement ps = conn().prepareStatement(
                "UPDATE confirm_token SET used=1 WHERE token=?")) {
            ps.setString(1, token);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IllegalStateException("消费确认令牌失败", e);
        }
    }

    // ── 密码加密 ───────────────────────────────────────────────────────────

    private String encrypt(String plain) {
        if (plain == null || plain.isEmpty()) return null;
        try {
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            javax.crypto.spec.GCMParameterSpec spec =
                    new javax.crypto.spec.GCMParameterSpec(128, new byte[12]);
            c.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(secretKey, "AES"),
                    spec);
            byte[] iv = c.getIV();
            byte[] enc = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + enc.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(enc, 0, combined, iv.length, enc.length);
            return Base64.getEncoder().encodeToString(combined);
        } catch (Exception e) {
            throw new IllegalStateException("加密数据源密码失败", e);
        }
    }

    private String decrypt(String enc) {
        if (enc == null || enc.isEmpty()) return null;
        try {
            byte[] combined = Base64.getDecoder().decode(enc);
            byte[] iv = new byte[12];
            System.arraycopy(combined, 0, iv, 0, 12);
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            javax.crypto.spec.GCMParameterSpec spec =
                    new javax.crypto.spec.GCMParameterSpec(128, iv);
            c.init(javax.crypto.Cipher.DECRYPT_MODE, new javax.crypto.spec.SecretKeySpec(secretKey, "AES"),
                    spec);
            byte[] plain = c.doFinal(combined, 12, combined.length - 12);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception e) {
            // 必须显式失败：返回 null 会让上层回退到脱敏占位符 ********，
            // 并把它当成真密码发给数据库，报出误导性的「密码错误」
            throw new SecretKeyMismatchException(
                    "数据源密码解密失败：本地密钥与元数据库不匹配。"
                            + "常见原因：① 更换过 archiving.storage.secret-key；"
                            + "② 元数据库来自其他环境；"
                            + "③ 历史数据由早期的进程级随机密钥加密（服务重启后必然解不开）。"
                            + "处理方式：编辑该数据源，重新填写密码并保存。", e);
        }
    }

    // ── 工具 ───────────────────────────────────────────────────────────────

    /** 生成 n 个问号占位符，逗号分隔。 */
    private static String placeholders(int n) {
        return String.join(",", java.util.Collections.nCopies(n, "?"));
    }

    /** 生成<b>严格单调递增</b>的日志 ID，保证 SSE 增量续推「无重无漏」。
     *
     * <p>形态：{@code yyyyMMddHHmmss} + 6 位秒内序号。
     * 秒内序号必须单调 —— 若用随机数，同一秒内写入的两条日志可能出现
     * 「后写的 ID 更小」，游标推进后就会漏掉这条日志。
     */
    private synchronized String newSeqId() {
        long sec = Instant.now().getEpochSecond();
        if (sec != logIdSecond) {
            logIdSecond = sec;
            logIdSeq = 0;
        } else {
            logIdSeq++;
        }
        return String.format("%012d%06d", sec, logIdSeq % 1_000_000L);
    }

    private static String str(String v, String def) {
        return v == null || v.isBlank() ? def : v;
    }

    private static List<String> splitCsv(String s) {
        if (s == null || s.isBlank()) return List.of();
        return java.util.Arrays.stream(s.split(",")).map(String::trim)
                .filter(x -> !x.isEmpty()).toList();
    }
}
