import java.sql.*;
import java.util.Properties;

/** 诊断 MySQL 连接失败的真实原因。 */
public class ProbeMysql {
    public static void main(String[] args) {
        String host = args[0], port = args[1], user = args[2], pass = args[3];

        String[] labels = {
            "A. 不带库名 + serverTimezone=Asia/Shanghai",
            "B. 不带库名 + 不带 serverTimezone",
            "C. 不带库名 + connectionTimeZone=SERVER",
        };
        String[] urls = {
            "jdbc:mysql://" + host + ":" + port + "/?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai",
            "jdbc:mysql://" + host + ":" + port + "/?useUnicode=true&characterEncoding=utf8",
            "jdbc:mysql://" + host + ":" + port + "/?useUnicode=true&characterEncoding=utf8&connectionTimeZone=SERVER",
        };

        for (int i = 0; i < urls.length; i++) {
            System.out.println("---- " + labels[i]);
            try (Connection c = DriverManager.getConnection(urls[i], user, pass)) {
                System.out.println("   连接成功");
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery("SHOW DATABASES")) {
                    while (rs.next()) {
                        String db = rs.getString(1);
                        if (!db.startsWith("information_schema") && !db.startsWith("mysql")
                                && !db.startsWith("performance_schema") && !db.startsWith("sys")) {
                            System.out.println("   库: [" + db + "]");
                        }
                    }
                }
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery("SELECT VERSION(), @@global.time_zone, @@session.time_zone")) {
                    rs.next();
                    System.out.println("   版本=" + rs.getString(1) + " global_tz=" + rs.getString(2)
                            + " session_tz=" + rs.getString(3));
                }
                return; // 第一个成功即可，后面不再试
            } catch (Exception e) {
                System.out.println("   失败: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
    }
}
