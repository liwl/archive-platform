
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Properties;

/**
 * 只读探针：在真机 MySQL 上复现「按时间窗分片」的校验差异，定位差异方向。
 *
 * <p>对应任务：task-da0473ceda44（实体_状态_历史 归档）
 * <ul>
 *   <li>分片 000000：[2025-06-20 16:18:44, 2025-07-20 16:18:44) → 搬移 12 行、删除 12 行、差异 0</li>
 *   <li>分片 000001：[2025-07-20 16:18:44, 2025-08-19 16:18:44) → 差异 12</li>
 * </ul>
 *
 * <p>本探针<b>只执行 SELECT</b>，不修改任何业务数据。
 */
public class ProbeTimeShardDiff {

    private static final String URL = ProbeCredentials.jdbcUrl("itmsv2cnpc");

    // 批次 ID：分片 ID 的前 12 位（引擎写入 ARCHIVE_BATCH_ID 的取值）
    private static final String BATCH = "067cfffe0d7e";
    private static final String COL_ID = "`编码`";
    private static final String COL_TS = "`开始时间`";

    public static void main(String[] args) throws Exception {
        Properties props = new Properties();
        props.setProperty("user", ProbeCredentials.user());
        props.setProperty("password", ProbeCredentials.password());

        try (Connection conn = DriverManager.getConnection(URL, props)) {
            System.out.println("已连接: " + conn.getMetaData().getDatabaseProductVersion());

            // ① 冷表的批次分布与行数
            print(conn, "冷表按批次统计",
                    "SELECT ARCHIVE_BATCH_ID, COUNT(*) c FROM ARC_COLD.`实体_状态_历史` GROUP BY ARCHIVE_BATCH_ID");

            // ② 热表总行数（确认生产数据未被误删）
            print(conn, "热表总行数",
                    "SELECT COUNT(*) FROM itmsv2cnpc.`实体_状态_历史`");

            // ③ 冷表总行数
            print(conn, "冷表总行数",
                    "SELECT COUNT(*) FROM ARC_COLD.`实体_状态_历史`");

            // ④ 分片 1 的热侧行数（时间窗内）
            String hotSide = "SELECT COUNT(*) FROM itmsv2cnpc.`实体_状态_历史` WHERE "
                    + COL_TS + " >= '2025-07-20 16:18:44' AND " + COL_TS + " < '2025-08-19 16:18:44'";
            print(conn, "分片1 热侧行数（时间窗内）", hotSide);

            // ⑤ 旧实现的冷侧：只按批次过滤（= 整个批次）
            print(conn, "分片1 冷侧行数（旧实现：仅批次）",
                    "SELECT COUNT(*) FROM ARC_COLD.`实体_状态_历史` WHERE ARCHIVE_BATCH_ID = '" + BATCH + "'");

            // ⑥ 新实现的冷侧：批次 + 同一时间窗
            print(conn, "分片1 冷侧行数（新实现：批次 + 时间窗）",
                    "SELECT COUNT(*) FROM ARC_COLD.`实体_状态_历史` WHERE ARCHIVE_BATCH_ID = '" + BATCH + "'"
                            + " AND " + COL_TS + " >= '2025-07-20 16:18:44' AND " + COL_TS + " < '2025-08-19 16:18:44'");

            // ⑦ 关键证据：旧冷侧里有多少行在热侧同范围内不存在（= 误报的差异）
            print(conn, "旧冷侧中热侧窗口内不存在的行数（= 误报差异）",
                    "SELECT COUNT(*) FROM ARC_COLD.`实体_状态_历史` c WHERE c.ARCHIVE_BATCH_ID = '" + BATCH + "'"
                            + " AND NOT EXISTS (SELECT 1 FROM itmsv2cnpc.`实体_状态_历史` h"
                            + " WHERE h.`编码` = c.`编码`"
                            + " AND h.`开始时间` >= '2025-07-20 16:18:44' AND h.`开始时间` < '2025-08-19 16:18:44')");

            // ⑧ 这些「多出来的行」分别落在哪个时间窗（应落在分片 0 的窗口）
            print(conn, "旧冷侧各行的时间（看它们属于哪个分片窗口）",
                    "SELECT `编码`, `开始时间` FROM ARC_COLD.`实体_状态_历史` WHERE ARCHIVE_BATCH_ID = '" + BATCH + "'"
                            + " ORDER BY `开始时间` LIMIT 15");

            // ⑨ 热表该表的整体时间分布（看分片窗口与数据的对应关系）
            print(conn, "热表按月份统计",
                    "SELECT DATE_FORMAT(`开始时间`, '%Y-%m') m, COUNT(*) c FROM itmsv2cnpc.`实体_状态_历史`"
                            + " GROUP BY m ORDER BY m");
        }
    }

    private static void print(Connection conn, String title, String sql) {
        System.out.println();
        System.out.println("── " + title);
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    if (i > 1) sb.append(" | ");
                    sb.append(rs.getString(i));
                }
                System.out.println("   " + sb);
            }
        } catch (Exception e) {
            System.out.println("   [查询失败] " + e.getMessage());
        }
    }
}
