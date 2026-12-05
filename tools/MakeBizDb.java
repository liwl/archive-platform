import java.sql.*;
import java.time.LocalDateTime;

/** 冒烟用：造一个带老数据与新数据的业务库。 */
public class MakeBizDb {
    public static void main(String[] args) throws Exception {
        String path = args[0];
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + path);
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS t_order ("
                    + "order_id INTEGER PRIMARY KEY, user_id INTEGER NOT NULL,"
                    + "order_amt REAL, status TEXT, created_at TEXT NOT NULL)");
            for (int i = 1; i <= 120; i++) {
                boolean old = i <= 100;
                String created = old
                        ? LocalDateTime.now().minusDays(200).toString()
                        : LocalDateTime.now().minusDays(5).toString();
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
