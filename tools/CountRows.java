import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读行数统计：{@code java CountRows <db> <table>} → 打印行数。
 *
 * <p>用于端到端脚本核对热/冷两侧行数（不走 HTTP，避免自证）。
 */
public class CountRows {
    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("usage: CountRows <db-file> <table>");
            return;
        }
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + args[0]);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM \"" + args[1] + "\"")) {
            rs.next();
            System.out.println(rs.getLong(1));
        }
    }
}
