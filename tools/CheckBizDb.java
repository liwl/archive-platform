import java.sql.*;

/** 检查冒烟业务库的热/冷两侧行数（冷库为独立 .cold.db 文件）。 */
public class CheckBizDb {
    public static void main(String[] args) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + args[0]);
             Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t_order")) {
                rs.next();
                System.out.println("hot rows = " + rs.getInt(1));
            }
            try (ResultSet rs = st.executeQuery("PRAGMA database_list")) {
                while (rs.next()) System.out.println("attached: " + rs.getString(2) + " -> " + rs.getString(3));
            }
        }
        // 冷库文件
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + args[1]);
             Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t_order")) {
                rs.next();
                System.out.println("cold rows = " + rs.getInt(1));
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT order_id, user_id, order_amt, status, substr(created_at,1,10), ARCHIVE_BATCH_ID "
                            + "FROM t_order ORDER BY order_id LIMIT 3")) {
                while (rs.next()) {
                    System.out.println("  cold row: " + rs.getInt(1) + " " + rs.getInt(2) + " "
                            + rs.getDouble(3) + " " + rs.getString(4) + " " + rs.getString(5)
                            + " batch=" + rs.getString(6));
                }
            }
        }
    }
}
