package com.archiver.core.engine;

import com.archiver.core.dialect.AbstractDialect;
import com.archiver.core.model.ArchiveChunk;
import com.archiver.core.model.ArchiveTask;
import com.archiver.core.spi.DbDialect;
import com.archiver.core.spi.TableMeta;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 分片执行器：完成 copy → verify → delete 三步。
 *
 * <p><b>一致性不变量</b>：允许重复，不允许丢失。
 * <pre>
 *   ① 复制到冷表  →  ② 校验通过  →  ③ 删除热表
 * </pre>
 * 任一步失败，最坏结果是同一行同时存在于冷热两侧（重复），绝不会两边都没有（丢失）。
 *
 * <p>校验失败时<b>绝不删除热表数据</b>，只把分片标记为 FAILED 并抛异常。
 */
public class ChunkExecutor {

    /** 单个分片的执行结果。 */
    public record Result(long movedRows, long deletedRows, boolean verified, String detail) {}

    /** 校验结果。 */
    public record VerifyOutcome(boolean ok, long diff, String detail) {}

    private final DbDialect dialect;

    public ChunkExecutor(DbDialect dialect) {
        this.dialect = dialect;
    }

    /**
     * 执行一个分片。
     *
     * @param connection 目标库连接（事务由调用方控制）
     * @param meta       源表元数据
     * @param task       任务定义
     * @param chunk      分片定义
     * @param batchId    归档批次 ID
     */
    public Result execute(Connection connection, TableMeta meta, ArchiveTask task,
                          ArchiveChunk chunk, String batchId) throws SQLException {

        String hotWhere = buildHotWhere(task, chunk);
        String coldWhere = buildColdWhere(task, chunk, batchId);
        List<Object> hotParams = hotParams(meta, task, chunk);
        List<Object> coldParams = coldParams(meta, task, chunk, batchId);
        List<String> columns = task.columns().isEmpty() ? meta.businessColumns() : task.columns();

        // 崩溃恢复：若上一轮已把本分片完整提交（热侧已删空、冷侧同批次留有行），
        // 直接视为完成。copy/verify/delete 在同一事务内提交，未提交时冷侧不会有
        // 本批次的行，因此该判据不会把「复制中崩溃」误判为已完成。
        if (alreadyArchived(connection, meta, task, hotWhere, coldWhere, hotParams, coldParams)) {
            return new Result(0, 0, true, "分片已归档（崩溃恢复），跳过重复执行");
        }

        // ① 复制
        long moved = copy(connection, meta, task, hotWhere, hotParams, columns, batchId);

        // ② 校验
        VerifyOutcome outcome = verify(connection, meta, task, hotWhere, coldWhere,
                hotParams, coldParams, columns);
        if (!outcome.ok()) {
            throw new VerificationFailedException(
                    "分片 " + chunk.chunkId() + " 校验失败，差异行数 " + outcome.diff()
                    + "。" + outcome.detail() + " 热表数据未删除，需人工修复。");
        }

        // ③ 删除
        long deleted = 0;
        if (task.deleteEnabled()) {
            deleted = delete(connection, meta, hotWhere, hotParams);
        }

        return new Result(moved, deleted, true, outcome.detail());
    }

    // ── WHERE 构造 ─────────────────────────────────────────────────────────

    /**
     * 热侧条件：主键区间（若有） + 时间窗（若有） + 归档时间上界。
     *
     * <p>双重条件是幂等的关键：只用时间条件删不干净；只用主键区间可能误删
     * 搬迁期间新写入的行。
     *
     * <p><b>可见性</b>：这是「分片范围条件」这一契约的公开表达，
     * 真机探针与端到端测试都需要直接取用并对比冷/热两侧条件。
     */
    public String buildHotWhere(ArchiveTask task, ArchiveChunk chunk) {
        List<String> conds = new ArrayList<>();
        if (chunk.rangeLo() != null || chunk.rangeHi() != null) {
            conds.add(dialect.quoteIdentifier(task.pkColumn()) + " BETWEEN ? AND ?");
        }
        if (chunk.timeLo() != null && chunk.timeHi() != null) {
            conds.add(dialect.quoteIdentifier(task.archiveTimeColumn()) + " >= ?");
            conds.add(dialect.quoteIdentifier(task.archiveTimeColumn()) + " < ?");
        }
        conds.add(dialect.quoteIdentifier(task.archiveTimeColumn()) + " < ?");
        return String.join(" AND ", conds);
    }

    /**
     * 冷侧条件：主键区间 + 时间窗 + 批次 ID。
     *
     * <p><b>范围条件必须与热侧一致</b>，这是双向差集成立的前提：
     * 差集比较的是「同一范围」的两个快照，若冷侧范围比热侧宽，
     * 多出来的行会被算成差异。
     *
     * <p>批次 ID 限定「本次归档写入的行」，但<b>单靠批次 ID 是不够的</b>：
     * 一个批次内的所有分片共用同一个批次 ID，而每个分片在复制→校验→删除后
     * 都会把热表对应行删掉。于是校验第 N 个分片时，冷侧会包含本批次
     * <b>前面分片已删除的行</b>，这些行在热侧窗口里不存在 →
     * 差集恒不为 0 → 从第二个分片起必然报「校验失败」。
     *
     * <p>该缺陷只在<b>按时间窗分片</b>时暴露：PK_RANGE 模式下主键区间本身
     * 就是范围界定，冷侧的主键区间已把其它分片的行排除。
     * TIME 模式下主键区间为空（{@code rangeLo/rangeHi} 为 null），
     * 冷侧若不补时间窗，就会退化成「整个批次」。
     *
     * <p><b>可见性</b>：与 {@link #buildHotWhere} 对称，真机探针需直接对比两侧条件。
     */
    public String buildColdWhere(ArchiveTask task, ArchiveChunk chunk, String batchId) {
        List<String> conds = new ArrayList<>();
        if (chunk.rangeLo() != null || chunk.rangeHi() != null) {
            conds.add(dialect.quoteIdentifier(task.pkColumn()) + " BETWEEN ? AND ?");
        }
        if (chunk.timeLo() != null && chunk.timeHi() != null) {
            conds.add(dialect.quoteIdentifier(task.archiveTimeColumn()) + " >= ?");
            conds.add(dialect.quoteIdentifier(task.archiveTimeColumn()) + " < ?");
        }
        conds.add(dialect.quoteIdentifier(AbstractDialect.COL_BATCH_ID) + " = ?");
        return String.join(" AND ", conds);
    }

    private List<Object> hotParams(TableMeta meta, ArchiveTask task, ArchiveChunk chunk) {
        List<Object> params = new ArrayList<>();
        if (chunk.rangeLo() != null || chunk.rangeHi() != null) {
            params.add(convertPk(meta, task, chunk.rangeLo()));
            params.add(convertPk(meta, task, chunk.rangeHi()));
        }
        if (chunk.timeLo() != null && chunk.timeHi() != null) {
            params.add(chunk.timeLo());
            params.add(chunk.timeHi());
        }
        params.add(task.cutoffTs());
        return params;
    }

    /**
     * 冷侧参数，顺序必须与 {@link #buildColdWhere} 的占位符顺序严格一致：
     * 主键下界、上界 → 时间窗下界、上界 → 批次 ID。
     */
    private List<Object> coldParams(TableMeta meta, ArchiveTask task, ArchiveChunk chunk, String batchId) {
        List<Object> params = new ArrayList<>();
        if (chunk.rangeLo() != null || chunk.rangeHi() != null) {
            params.add(convertPk(meta, task, chunk.rangeLo()));
            params.add(convertPk(meta, task, chunk.rangeHi()));
        }
        if (chunk.timeLo() != null && chunk.timeHi() != null) {
            params.add(chunk.timeLo());
            params.add(chunk.timeHi());
        }
        params.add(batchId);
        return params;
    }

    /**
     * 主键参数绑定：以<b>源表元数据</b>的实际类型为准，而不是任务里声明的 {@code pkType}。
     *
     * <p>两者不一致时按声明类型转换会直接炸库：达梦对 VARCHAR 主键绑定 Long 参数会报
     * 「无法比较的数据类型」。规划阶段发现「主键为字符串类型」时也会退化为单分片，
     * 执行阶段必须跟着按字符串绑定，否则同一分片前后判断自相矛盾。
     */
    Object convertPk(TableMeta meta, ArchiveTask task, String value) {
        if (value == null) return null;
        TableMeta.ColumnMeta cm = meta == null ? null : meta.column(task.pkColumn());
        boolean numeric = cm != null
                ? cm.isNumeric()
                : task.pkType() == ArchiveTask.PkType.NUMERIC;
        if (!numeric) return value;
        try {
            BigDecimal bd = new BigDecimal(value);
            // 整数值主键用 Long 绑定：各库对整型参数的类型推断最稳定
            // （SQLite 绑 Long 得 INTEGER，绑 BigDecimal 会落成 TEXT）
            if (bd.stripTrailingZeros().scale() <= 0) {
                try {
                    return bd.longValueExact();
                } catch (ArithmeticException ignored) {
                    return bd;
                }
            }
            return bd;
        } catch (NumberFormatException e) {
            return value;
        }
    }

    // ── 三步 ───────────────────────────────────────────────────────────────

    private long copy(Connection connection, TableMeta meta, ArchiveTask task, String hotWhere,
                      List<Object> hotParams, List<String> columns, String batchId)
            throws SQLException {
        List<String> extras = dialect.extraColumnNames();
        List<DbDialect.SqlStatement> statements = dialect.buildUpsertCopySql(
                meta, task.coldSchema(), task.coldTable(), columns, extras, hotWhere);

        long total = 0;
        for (DbDialect.SqlStatement st : statements) {
            try (PreparedStatement ps = connection.prepareStatement(st.sql())) {
                bind(ps, st.plan(), batchParams(batchId), hotParams, null);
                total += ps.executeUpdate();
            }
        }
        return total;
    }

    /** 批次组参数：批次 ID + 归档时刻。 */
    private List<Object> batchParams(String batchId) {
        return List.of(batchId, LocalDateTime.now());
    }

    private long delete(Connection connection, TableMeta meta, String hotWhere,
                        List<Object> hotParams) throws SQLException {
        String sql = dialect.buildDeleteSql(meta, hotWhere);
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            bind(ps, DbDialect.ParamPlan.of(DbDialect.ParamGroup.WHERE), null, hotParams, null);
            return ps.executeUpdate();
        }
    }
    /**
     * 判断分片是否已在上一轮完整提交。
     *
     * <p>进程在「业务事务 commit 之后、SQLite 分片状态置 DONE 之前」崩溃时，
     * 重启会把该分片重置为 PENDING 并重跑。此时热侧范围已被删除、冷侧同批次
     * 仍有已校验通过的数据；若照常执行 copy/verify，源侧为空而校验差集非零，
     * 分片会被永久钉死为 FAILED。
     *
     * <p>copy/verify/delete 同属一个事务：未提交时冷侧绝不会出现本批次的行，
     * 因此「热侧 0 行且冷侧同批次有行」只可能来自一次成功提交。
     */
    private boolean alreadyArchived(Connection connection, TableMeta meta, ArchiveTask task,
                                    String hotWhere, String coldWhere, List<Object> hotParams,
                                    List<Object> coldParams) throws SQLException {
        if (!task.deleteEnabled()) return false;
        String hotCountSql = "SELECT COUNT(*) FROM "
                + dialect.qualify(meta.schema(), meta.table()) + " WHERE " + hotWhere;
        String coldCountSql = "SELECT COUNT(*) FROM "
                + dialect.qualify(task.coldSchema(), task.coldTable()) + " WHERE " + coldWhere;
        long hot = queryLong(connection, hotCountSql,
                DbDialect.ParamPlan.of(DbDialect.ParamGroup.WHERE), hotParams, null);
        long cold = queryLong(connection, coldCountSql,
                DbDialect.ParamPlan.of(DbDialect.ParamGroup.COLD_WHERE), null, coldParams);
        return hot == 0 && cold > 0;
    }

    private VerifyOutcome verify(Connection connection, TableMeta meta, ArchiveTask task,
                                 String hotWhere, String coldWhere, List<Object> hotParams,
                                 List<Object> coldParams, List<String> columns) throws SQLException {
        return switch (task.verifyMode()) {
            case COUNT -> verifyCount(connection, meta, task, hotWhere, coldWhere, hotParams, coldParams);
            case SET_DIFF -> verifySetDiff(connection, meta, task, hotWhere, coldWhere,
                    hotParams, coldParams, columns);
            case SAMPLE -> verifySample(connection, meta, task, hotWhere, hotParams, columns);
        };
    }

    private VerifyOutcome verifyCount(Connection connection, TableMeta meta, ArchiveTask task,
                                      String hotWhere, String coldWhere, List<Object> hotParams,
                                      List<Object> coldParams) throws SQLException {
        String hotCountSql = "SELECT COUNT(*) FROM "
                + dialect.qualify(meta.schema(), meta.table()) + " WHERE " + hotWhere;
        String coldCountSql = "SELECT COUNT(*) FROM "
                + dialect.qualify(task.coldSchema(), task.coldTable()) + " WHERE " + coldWhere;
        // 两侧各自单独计数：各自的占位符只对应自己那一组参数
        long hot = queryLong(connection, hotCountSql,
                DbDialect.ParamPlan.of(DbDialect.ParamGroup.WHERE), hotParams, null);
        long cold = queryLong(connection, coldCountSql,
                DbDialect.ParamPlan.of(DbDialect.ParamGroup.COLD_WHERE), null, coldParams);
        long diff = Math.abs(hot - cold);
        return new VerifyOutcome(diff == 0, diff, "COUNT 热=" + hot + " 冷=" + cold);
    }

    private VerifyOutcome verifySetDiff(Connection connection, TableMeta meta, ArchiveTask task,
                                        String hotWhere, String coldWhere, List<Object> hotParams,
                                        List<Object> coldParams, List<String> columns)
            throws SQLException {
        List<DbDialect.SqlStatement> statements = dialect.buildVerifySetDiffSqls(
                meta, task.coldSchema(), task.coldTable(), columns, hotWhere, coldWhere);
        long diff = 0;
        for (DbDialect.SqlStatement st : statements) {
            diff += queryLong(connection, st.sql(), st.plan(), hotParams, coldParams);
        }
        return new VerifyOutcome(diff == 0, diff, "SET_DIFF 差异=" + diff);
    }

    private VerifyOutcome verifySample(Connection connection, TableMeta meta, ArchiveTask task,
                                        String hotWhere, List<Object> hotParams, List<String> columns)
            throws SQLException {
        String sampleSql = dialect.buildSampleRowsSql(meta, columns, hotWhere,
                task.verifySampleSize());
        String byPkSql = dialect.buildSelectByPkSql(meta, task.coldSchema(), task.coldTable(), columns);

        long diff = 0;
        try (PreparedStatement sample = connection.prepareStatement(sampleSql);
             PreparedStatement byPk = connection.prepareStatement(byPkSql)) {
            bind(sample, DbDialect.ParamPlan.of(DbDialect.ParamGroup.WHERE), null, hotParams, null);
            try (ResultSet rs = sample.executeQuery()) {
                while (rs.next()) {
                    byPk.clearParameters();
                    for (int i = 0; i < meta.primaryKeys().size(); i++) {
                        int idx = columns.indexOf(meta.primaryKeys().get(i));
                        byPk.setObject(i + 1, idx >= 0 ? rs.getObject(idx + 1) : null);
                    }
                    boolean match;
                    try (ResultSet crs = byPk.executeQuery()) {
                        match = crs.next();
                        if (match) {
                            for (int i = 0; i < columns.size(); i++) {
                                Object a = rs.getObject(i + 1);
                                Object b = crs.getObject(i + 1);
                                if (!valuesEqual(a, b)) { match = false; break; }
                            }
                        }
                    }
                    if (!match) diff++;
                }
            }
        }
        return new VerifyOutcome(diff == 0, diff, "SAMPLE 差异=" + diff);
    }

    private boolean valuesEqual(Object a, Object b) {
        if (a == null && b == null) return true;
        if (a == null || b == null) return false;
        if (a instanceof Number && b instanceof Number) {
            return new BigDecimal(a.toString()).compareTo(new BigDecimal(b.toString())) == 0;
        }
        return a.equals(b);
    }

    // ── 参数绑定 ───────────────────────────────────────────────────────────

    /**
     * 按参数组顺序绑定占位符。
     *
     * @param plan        参数组顺序，必须与 SQL 中 {@code ?} 的出现顺序一致
     * @param batchParams BATCH 组的参数（批次 ID、归档时刻）
     * @param whereParams WHERE 组的参数
     * @param coldParams  COLD_WHERE 组的参数
     */
    private void bind(PreparedStatement ps, DbDialect.ParamPlan plan, List<Object> batchParams,
                      List<Object> whereParams, List<Object> coldParams) throws SQLException {
        int idx = 1;
        for (DbDialect.ParamGroup group : plan.groups()) {
            switch (group) {
                case BATCH -> {
                    if (batchParams == null) break;
                    for (Object p : batchParams) setParam(ps, idx++, p);
                }
                case WHERE -> {
                    if (whereParams == null) break;
                    for (Object p : whereParams) setParam(ps, idx++, p);
                }
                case COLD_WHERE -> {
                    if (coldParams == null) break;
                    for (Object p : coldParams) setParam(ps, idx++, p);
                }
            }
        }
    }

    private void setParam(PreparedStatement ps, int idx, Object value) throws SQLException {
        if (value == null) {
            ps.setObject(idx, null);
        } else if (value instanceof LocalDateTime ldt) {
            // 时间参数交给方言：不同库的时间列存储形态不同，绑定方式必须对齐
            dialect.setTimeParam(ps, idx, ldt);
        } else if (value instanceof Timestamp ts) {
            ps.setTimestamp(idx, ts);
        } else if (value instanceof BigDecimal bd) {
            ps.setBigDecimal(idx, bd);
        } else if (value instanceof Number n) {
            ps.setObject(idx, n);
        } else {
            ps.setObject(idx, value);
        }
    }

    private long queryLong(Connection connection, String sql, DbDialect.ParamPlan plan,
                           List<Object> whereParams, List<Object> coldParams) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            bind(ps, plan, null, whereParams, coldParams);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /** 校验失败异常。抛出后热表数据保持不变。 */
    public static class VerificationFailedException extends RuntimeException {
        public VerificationFailedException(String message) {
            super(message);
        }
    }
}
