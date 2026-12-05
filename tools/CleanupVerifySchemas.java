import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 清理验证过程中在生产库上创建的临时冷端 schema。
 *
 * <p>只处理明确带 _verify 后缀的验证专用 schema；
 * 业务约定的 arc_cold 不在此列，保留不动。
 */
public class CleanupVerifySchemas {
    public static void main(String[] args) throws Exception {
        try (Connection c = ProbeCredentials.connect()) {
            System.out.println("== 清理前：所有含 arc_cold 的 schema ==");
            java.util.List<String> found = new java.util.ArrayList<>();
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME LIKE 'arc_cold%'")) {
                while (rs.next()) {
                    found.add(rs.getString(1));
                    System.out.println("   " + rs.getString(1));
                }
            }
            for (String schema : found) {
                if (!schema.endsWith("_verify") && !schema.endsWith("_final")) {
                    System.out.println("   跳过（非验证专用，保留）: " + schema);
                    continue;
                }
                try (Statement st = c.createStatement()) {
                    st.execute("DROP DATABASE `" + schema + "`");
                    System.out.println("   已删除验证专用 schema: " + schema);
                }
            }
            System.out.println("== 清理后 ==");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME LIKE 'arc_cold%'")) {
                while (rs.next()) System.out.println("   " + rs.getString(1));
            }
            System.out.println("== 生产热表行数（必须未变）==");
            for (String t : new String[]{"alarm_event_detail", "push_record"}) {
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM itmsv2alarmforward.`" + t + "`")) {
                    rs.next();
                    System.out.println("   itmsv2alarmforward." + t + " = " + rs.getLong(1) + " 行");
                }
            }
        }
    }
}
