import java.sql.*;

/**
 * 只读检查：本地元数据库里各任务的当前状态。
 *
 * <p>重点看：保留期、cron、是否还有未完成分片、
 * 以及「全部完成 → 下一轮会按新水位线重新规划」的任务有哪些。
 */
public class ProbeMeta {
    public static void main(String[] args) throws Exception {
        String db = args[0];
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement st = c.createStatement()) {
            System.out.println("== 任务 ==");
            try (ResultSet rs = st.executeQuery(
                    "SELECT task_id, name, hot_table, retention_days, cutoff_ts, state, "
                            + "total_chunks, done_chunks, moved_rows, deleted_rows, cron, enabled "
                            + "FROM task ORDER BY updated_at DESC")) {
                while (rs.next()) {
                    System.out.println("  " + rs.getString(1) + "  " + rs.getString(2));
                    System.out.println("     表=" + rs.getString(3)
                            + "  保留期=" + rs.getInt(4) + "天"
                            + "  水位线=" + rs.getString(5));
                    System.out.println("     状态=" + rs.getString(6)
                            + "  分片=" + rs.getInt(7) + "/" + rs.getInt(8)
                            + "  搬移=" + rs.getLong(9) + "  删除=" + rs.getLong(10));
                    System.out.println("     cron=" + rs.getString(11)
                            + "  enabled=" + rs.getInt(12));
                }
            }
            System.out.println("== 分片状态分布 ==");
            try (ResultSet rs = st.executeQuery(
                    "SELECT task_id, state, COUNT(*) FROM chunk GROUP BY task_id, state")) {
                while (rs.next()) {
                    System.out.println("  " + rs.getString(1) + "  " + rs.getString(2)
                            + " = " + rs.getInt(3));
                }
            }
        }
    }
}
