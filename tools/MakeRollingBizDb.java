import java.sql.*;
import java.time.LocalDateTime;

/**
 * 冒烟用：造一个「分三档新旧」的业务库，用于验证滚动水位线。
 *
 * <p>行分布：
 * <ul>
 *   <li>id 1..100：200 天前 → 保留期 90 天时应被归档；</li>
 *   <li>id 101..120：45 天前 → 保留期 90 天时不够老（留在热表），
 *       把保留期改小（或时间推进）后应被归档 —— 这就是「新变老的数据」；</li>
 *   <li>id 121..140：5 天前 → 任何保留期下都应留在热表。</li>
 * </ul>
 */
public class MakeRollingBizDb {
    public static void main(String[] args) throws Exception {
        String path = args[0];
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + path);
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS t_order ("
                    + "order_id INTEGER PRIMARY KEY, user_id INTEGER NOT NULL,"
                    + "order_amt REAL, status TEXT, created_at TEXT NOT NULL)");
            st.execute("DELETE FROM t_order");
            for (int i = 1; i <= 140; i++) {
                int age;
                if (i <= 100) age = 200;
                else if (i <= 120) age = 45;
                else age = 5;
                String created = LocalDateTime.now().minusDays(age).toString();
                st.execute("INSERT INTO t_order VALUES (" + i + ", " + (i % 7) + ", "
                        + (i * 1.5) + ", 'DONE', '" + created + "')");
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t_order")) {
                rs.next();
                System.out.println("biz rows = " + rs.getInt(1));
            }
        }
    }
}
