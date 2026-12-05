import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Properties;

/**
 * 只读探针：查看真机热表与冷表的时间分布，
 * 用来解释「第二次执行为什么不搬新数据」。
 */
public class ProbeTimeDistribution {
    public static void main(String[] args) throws Exception {
        String table = args.length > 0 ? args[0] : "实体_状态_历史";
        String timeCol = args.length > 1 ? args[1] : "开始时间";

        try (Connection conn = ProbeCredentials.connect("itmsv2cnpc")) {
            System.out.println("== 热表按月份分布 ==");
            groupByMonth(conn, "itmsv2cnpc", table, timeCol);
            System.out.println("== 冷表按月份分布 ==");
            groupByMonth(conn, "ARC_COLD", table, timeCol);

            System.out.println("== 冷表批次分布 ==");
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT ARCHIVE_BATCH_ID, COUNT(*), MIN(`" + timeCol + "`), MAX(`" + timeCol + "`) "
                            + "FROM ARC_COLD.`" + table + "` GROUP BY ARCHIVE_BATCH_ID")) {
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        System.out.println("  batch=" + rs.getString(1)
                                + " 行数=" + rs.getLong(2)
                                + " 时间 " + rs.getString(3) + " ~ " + rs.getString(4));
                    }
                }
            }
        }
    }

    private static void groupByMonth(Connection conn, String schema, String table, String timeCol)
            throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT DATE_FORMAT(`" + timeCol + "`, '%Y-%m') AS ym, COUNT(*) "
                        + "FROM `" + schema + "`.`" + table + "` GROUP BY ym ORDER BY ym")) {
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    System.out.println("  " + rs.getString(1) + " : " + rs.getLong(2) + " 行");
                }
            }
        } catch (Exception e) {
            System.out.println("  查询失败: " + e.getMessage());
        }
    }
}
