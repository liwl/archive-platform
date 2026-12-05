import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Properties;

/**
 * 只读探针：按天统计真机热表的时间分布，
 * 用来预估「水位线每天前移一天，会多归档多少行」。
 */
public class ProbeDailyHistogram {
    public static void main(String[] args) throws Exception {
        String table = args.length > 0 ? args[0] : "实体_状态_历史";
        String timeCol = args.length > 1 ? args[1] : "开始时间";
        int days = args.length > 2 ? Integer.parseInt(args[2]) : 8;

        try (Connection conn = ProbeCredentials.connect("itmsv2cnpc")) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT DATE(`" + timeCol + "`) AS d, COUNT(*) FROM `" + table + "` "
                            + "GROUP BY d ORDER BY d LIMIT " + days)) {
                try (ResultSet rs = ps.executeQuery()) {
                    System.out.println("== 热表按天分布（最早 " + days + " 天）==");
                    while (rs.next()) {
                        System.out.println("  " + rs.getString(1) + " : " + rs.getLong(2) + " 行");
                    }
                }
            }
        }
    }
}
