import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/** 只读：查看生产表的时间列分布，为「归档时间列」选型提供依据。 */
public class ProbeTimeCols {
    public static void main(String[] args) throws Exception {
        try (Connection c = ProbeCredentials.connect()) {
            for (String t : new String[]{"alarm_event_detail", "push_record"}) {
                System.out.println("== " + t + " ==");
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SHOW COLUMNS FROM itmsv2alarmforward.`" + t + "`")) {
                    while (rs.next()) {
                        String name = rs.getString("Field");
                        String type = rs.getString("Type");
                        boolean looksTime = name.toLowerCase().matches(".*(at|time|date|creat|updat).*");
                        if (looksTime) {
                            System.out.println("   时间候选列: " + name + "  " + type);
                        }
                    }
                }
                // 对 DATETIME 列给出实际范围
                for (String col : new String[]{"CreatedAt", "UpdatedAt", "AlarmTime", "NextRetryTime"}) {
                    try (Statement st = c.createStatement();
                         ResultSet rs = st.executeQuery(
                                 "SELECT MIN(`" + col + "`), MAX(`" + col + "`) FROM itmsv2alarmforward.`" + t + "`")) {
                        if (rs.next()) {
                            String min = rs.getString(1), max = rs.getString(2);
                            if (min != null) {
                                System.out.println("   " + col + "  范围: " + min + "  →  " + max);
                            }
                        }
                    } catch (Exception ignored) {
                        // 该列不存在
                    }
                }
            }
            System.out.println("== 当前时间与保留期对照 ==");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT NOW(), DATE_SUB(NOW(), INTERVAL 90 DAY)")) {
                rs.next();
                System.out.println("   服务器 NOW()          = " + rs.getString(1));
                System.out.println("   90 天前水位线         = " + rs.getString(2));
            }
        }
    }
}
