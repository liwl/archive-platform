package com.archiver.core.engine;

import com.archiver.core.dialect.AbstractDialect;
import com.archiver.core.model.ArchiveTask;
import com.archiver.core.spi.DbDialect;
import com.archiver.core.spi.TableMeta;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 分片规划器：根据表特征与任务配置生成分片计划。
 *
 * <p>策略优先级：
 * <ol>
 *   <li>归档时间列有索引 → {@code TIME}：按时间窗口切分，最优；</li>
 *   <li>否则 → {@code PK_RANGE}：按主键区间等宽切分。</li>
 * </ol>
 *
 * <p><b>效率警告</b>：时间列通常无索引（不允许改原表结构），绝大多数表会落到
 * {@code PK_RANGE} 模式。这要求主键单调递增，否则分片内的 DELETE 会做大量
 * 无效行扫描。规划器会对非单调主键给出告警。
 */
public class ChunkPlanner {

    /** 规划结果。 */
    public record Plan(ArchiveTask.ShardKeyType shardKeyType, List<PlanItem> items, String warning) {
        public Plan {
            items = List.copyOf(items);
        }
    }

    /** 单个分片的规划描述。 */
    public record PlanItem(int shardNo, Object pkLo, Object pkHi,
                           LocalDateTime timeLo, LocalDateTime timeHi) {}

    /** 时间模式下的窗口大小（天）。 */
    private static final int TIME_WINDOW_DAYS = 30;

    public Plan plan(Connection connection, DbDialect dialect, TableMeta meta, ArchiveTask task) {
        ArchiveTask.ShardKeyType requested = task.shardKeyType();
        boolean timeIndexed = meta.hasIndexLeading(task.archiveTimeColumn());

        // 归档时间列若是字符类型，时间比较退化为字典序比较。
        // 这类表在生产中很常见（如把时间存成 varchar 的 AlarmTime），
        // 选错列的表现是「静默搬 0 行」——不报错，只是什么都不搬，极难察觉。
        String typeWarning = timeColumnTypeWarning(meta, task.archiveTimeColumn());

        if (requested == ArchiveTask.ShardKeyType.AUTO) {
            requested = timeIndexed ? ArchiveTask.ShardKeyType.TIME : ArchiveTask.ShardKeyType.PK_RANGE;
        }
        if (requested == ArchiveTask.ShardKeyType.TIME && !timeIndexed) {
            String warning = "归档时间列 " + task.archiveTimeColumn()
                    + " 上无索引，按时间分片会退化为全表扫描，已自动降级为按主键区间分片。"
                    + "该降级要求主键单调递增，否则分片效率会显著下降。";
            return planByPkRange(connection, dialect, meta, task, joinWarning(typeWarning, warning));
        }
        if (requested == ArchiveTask.ShardKeyType.PK_RANGE) {
            return planByPkRange(connection, dialect, meta, task, typeWarning);
        }
        return planByTime(connection, dialect, meta, task, typeWarning);
    }

    /**
     * 归档时间列为字符类型时的告警。
     *
     * <p>字符列的时间比较是字典序：只有存储格式与平台写入格式
     * （{@code yyyy-MM-dd HH:mm:ss}）一致时，比较结果才等价于时间序。
     * 格式不同（例如存成 {@code yyyy/MM/dd HH:mm:ss}）时，
     * 分隔符 {@code '/'(0x2F) > '-'(0x2D)} 会让所有行都判定为「未过期」，
     * 归档静默搬 0 行，且不产生任何错误。
     */
    private String timeColumnTypeWarning(TableMeta meta, String timeColumn) {
        TableMeta.ColumnMeta cm = meta.column(timeColumn);
        if (cm == null) {
            return "归档时间列 " + timeColumn + " 在源表中不存在，请检查列名。";
        }
        if (!cm.isString()) return null;
        return "归档时间列 " + timeColumn + " 是字符类型（" + cm.typeName() + "），"
                + "时间比较将退化为字典序比较。请确认其存储格式为 yyyy-MM-dd HH:mm:ss，"
                + "否则会静默搬 0 行（不报错、不告警）。若该表另有 datetime 类型的创建时间列，"
                + "建议优先选用。";
    }

    // ── TIME 模式 ──────────────────────────────────────────────────────────

    private Plan planByTime(Connection connection, DbDialect dialect, TableMeta meta, ArchiveTask task,
                           String extraWarning) {
        LocalDateTime cutoff = task.cutoffTs();
        LocalDateTime oldest = queryOldestTime(connection, dialect, meta, task);
        if (oldest == null) {
            return new Plan(ArchiveTask.ShardKeyType.TIME, List.of(),
                    joinWarning(extraWarning, "无满足归档条件的行"));
        }

        List<PlanItem> items = new ArrayList<>();
        int shardNo = 0;
        LocalDateTime cursor = oldest;
        while (cursor.isBefore(cutoff)) {
            LocalDateTime windowEnd = cursor.plusDays(TIME_WINDOW_DAYS);
            if (windowEnd.isAfter(cutoff)) windowEnd = cutoff;
            items.add(new PlanItem(shardNo++, null, null, cursor, windowEnd));
            cursor = windowEnd;
        }
        return new Plan(ArchiveTask.ShardKeyType.TIME, items, extraWarning);
    }
    private LocalDateTime queryOldestTime(Connection connection, DbDialect dialect,
                                          TableMeta meta, ArchiveTask task) {
        String sql = "SELECT MIN(" + dialect.quoteIdentifier(task.archiveTimeColumn()) + ") FROM "
                + dialect.qualify(meta.schema(), meta.table())
                + " WHERE " + dialect.quoteIdentifier(task.archiveTimeColumn()) + " < ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            dialect.setTimeParam(ps, 1, task.cutoffTs());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return dialect.readTime(rs, 1);
                }
            }
        } catch (SQLException e) {
            throw new com.archiver.core.dialect.DialectException("查询最旧归档时间失败", e);
        }
        return null;
    }

    // ── PK_RANGE 模式 ──────────────────────────────────────────────────────

    private Plan planByPkRange(Connection connection, DbDialect dialect, TableMeta meta,
                               ArchiveTask task, String extraWarning) {
        String pk = task.pkColumn();
        if (pk == null || pk.isBlank()) {
            throw new com.archiver.core.dialect.DialectException(
                    "按主键区间分片需要单列主键，当前表主键为: " + meta.primaryKeys());
        }
        if (meta.primaryKeys().size() != 1) {
            throw new com.archiver.core.dialect.DialectException(
                    "复合主键暂不支持按主键区间分片: " + meta.primaryKeys());
        }

        String col = dialect.quoteIdentifier(pk);
        String timeCol = dialect.quoteIdentifier(task.archiveTimeColumn());
        String table = dialect.qualify(meta.schema(), meta.table());
        // 水位线必须作用在归档时间列上：主键范围是「满足归档条件的行」的主键跨度。
        // 若误加在主键列上（order_id < 时间戳），PG/MySQL 会直接报类型不匹配，
        // SQLite 则会把整数与文本比较、恒为真，退化成全表主键范围。
        String where = timeCol + " < ?";
        String minSql = "SELECT MIN(" + col + "), MAX(" + col + ") FROM " + table + " WHERE " + where;

        Object min;
        Object max;
        try (PreparedStatement ps = connection.prepareStatement(minSql)) {
            dialect.setTimeParam(ps, 1, task.cutoffTs());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return new Plan(ArchiveTask.ShardKeyType.PK_RANGE, List.of(),
                            joinWarning(extraWarning, "无满足归档条件的行"));
                }
                min = rs.getObject(1);
                max = rs.getObject(2);
            }
        } catch (SQLException e) {
            throw new com.archiver.core.dialect.DialectException("查询主键范围失败", e);
        }
        if (min == null || max == null) {
            // 注意：类型告警不能被「无满足归档条件的行」覆盖。
            // 字符类型时间列正是「静默搬 0 行」的典型成因，
            // 若此处只回显「无满足归档条件的行」，用户会误判为数据还不够老。
            return new Plan(ArchiveTask.ShardKeyType.PK_RANGE, List.of(),
                    joinWarning(extraWarning, "无满足归档条件的行"));
        }

        List<PlanItem> items = new ArrayList<>();
        String warning = extraWarning;

        if (task.pkType() == ArchiveTask.PkType.NUMERIC && min instanceof Number) {
            long lo = ((Number) min).longValue();
            long hi = ((Number) max).longValue();
            if (hi <= lo) {
                items.add(new PlanItem(0, String.valueOf(lo), String.valueOf(hi), null, null));
            } else {
                long total = hi - lo + 1;
                int chunkCount = (int) Math.max(1, Math.min(100000,
                        (total + task.chunkSize() - 1) / task.chunkSize()));
                long step = (total + chunkCount - 1) / chunkCount;
                for (int i = 0; i < chunkCount; i++) {
                    long s = lo + (long) i * step;
                    long e = (i == chunkCount - 1) ? hi : Math.min(hi, s + step - 1);
                    if (s > e) continue;
                    items.add(new PlanItem(items.size(), String.valueOf(s), String.valueOf(e), null, null));
                }
            }
        } else {
            // 字符串主键：无法按值等宽切分，退化为单片
            warning = joinWarning(warning,
                    "主键为字符串类型，无法等宽切分，整个归档区间作为单个分片处理。");
            items.add(new PlanItem(0, String.valueOf(min), String.valueOf(max), null, null));
        }

        return new Plan(ArchiveTask.ShardKeyType.PK_RANGE, items, warning);
    }

    private String joinWarning(String a, String b) {
        if (a == null || a.isBlank()) return b;
        if (b == null || b.isBlank()) return a;
        return a + " " + b;
    }

    /** 归档元数据列定义。 */
    public static java.util.Map<String, String> extraColumns() {
        return AbstractDialect.defaultExtraColumns();
    }
}
