import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Properties;

/**
 * 只读探针：统计某个表在当前水位线下的待归档行数与时间跨度。
 *
 * <p>用于执行归档前评估生产影响面（本次会从热表删除多少行）。
 */
public class ProbeArchiveScope {

    public static void main(String[] args) throws Exception {
        String table = "实体_状态_历史";
        String timeCol = "开始时间";
        String cutoff = args.length > 0 ? args[0] : "2026-09-06 18:21:10";

        try (Connection conn = ProbeCredentials.connect("itmsv2cnpc")) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*), MIN(`" + timeCol + "`), MAX(`" + timeCol + "`) FROM `" + table + "`"
                            + " WHERE `" + timeCol + "` < ?")) {
                ps.setString(1, cutoff);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        System.out.println("待归档行数（< 水位线 " + cutoff + "）: " + rs.getLong(1));
                        System.out.println("时间跨度: " + rs.getString(2) + " ~ " + rs.getString(3));
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM `" + table + "`")) {
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        System.out.println("热表总行数: " + rs.getLong(1));
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM ARC_COLD.`" + table + "`")) {
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        System.out.println("冷表已归档行数: " + rs.getLong(1));
                    }
                }
            }
        }
    }
}
