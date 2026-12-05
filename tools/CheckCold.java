import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读检查：确认验证过程中在生产库上留下的 arc_cold 冷端对象及其数据量。
 */
public class CheckCold {
    public static void main(String[] args) throws Exception {
        String url = ProbeCredentials.jdbcUrl();
        try (Connection c = DriverManager.getConnection(url, ProbeCredentials.user(),
                ProbeCredentials.password())) {
            System.out.println("== arc_cold 库中的表 ==");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT TABLE_NAME, TABLE_ROWS FROM information_schema.TABLES "
                                 + "WHERE TABLE_SCHEMA='arc_cold'")) {
                while (rs.next()) {
                    System.out.println("   " + rs.getString(1) + "  估算行数=" + rs.getLong(2));
                }
            }
            System.out.println("== 精确行数 ==");
            for (String t : new String[]{"alarm_event_detail", "push_record"}) {
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM arc_cold.`" + t + "`")) {
                    rs.next();
                    System.out.println("   arc_cold." + t + " = " + rs.getLong(1) + " 行");
                } catch (Exception e) {
                    System.out.println("   arc_cold." + t + " 不存在: " + e.getMessage());
                }
            }
            System.out.println("== 生产热表行数（应未变）==");
            for (String t : new String[]{"alarm_event_detail", "push_record"}) {
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM itmsv2alarmforward.`" + t + "`")) {
                    rs.next();
                    System.out.println("   itmsv2alarmforward." + t + " = " + rs.getLong(1) + " 行");
                }
            }
            System.out.println("== 数据库清单 ==");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SHOW DATABASES")) {
                while (rs.next()) System.out.println("   " + rs.getString(1));
            }
        }
    }
}
