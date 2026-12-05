import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/** 探测 MySQL 目标库：版本、时区、表清单与候选归档表。 */
public class ProbeMysql2 {
    public static void main(String[] args) throws Exception {
        String url = "jdbc:mysql://" + args[0] + ":" + args[1] + "/" + args[4]
                + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai";
        try (Connection c = DriverManager.getConnection(url, args[2], args[3])) {
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                     "SELECT VERSION(), @@global.time_zone, @@session.time_zone, @@character_set_database")) {
                rs.next();
                System.out.println("version=" + rs.getString(1) + " global_tz=" + rs.getString(2)
                        + " session_tz=" + rs.getString(3) + " charset=" + rs.getString(4));
            }
            System.out.println("---- 表清单（行数 / 主键 / 时间列候选）----");
            List<String> tables = new ArrayList<>();
            List<Long> rows = new ArrayList<>();
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                     "SELECT t.TABLE_NAME, t.TABLE_ROWS FROM information_schema.TABLES t "
                   + "WHERE t.TABLE_SCHEMA = '" + args[4] + "' AND t.TABLE_TYPE='BASE TABLE' "
                   + "ORDER BY t.TABLE_ROWS DESC LIMIT 15")) {
                while (rs.next()) {
                    tables.add(rs.getString(1));
                    rows.add(rs.getLong(2));
                }
            }
            for (int i = 0; i < tables.size(); i++) {
                String tb = tables.get(i);
                String pk = "";
                String timeCol = "";
                try (Statement st = c.createStatement();
                     ResultSet p = st.executeQuery(
                         "SELECT COLUMN_NAME FROM information_schema.KEY_COLUMN_USAGE "
                       + "WHERE TABLE_SCHEMA='" + args[4] + "' AND TABLE_NAME='" + tb
                       + "' AND CONSTRAINT_NAME='PRIMARY'")) {
                    StringBuilder sb = new StringBuilder();
                    while (p.next()) sb.append(p.getString(1)).append(",");
                    pk = sb.toString();
                }
                try (Statement st = c.createStatement();
                     ResultSet p = st.executeQuery(
                         "SELECT COLUMN_NAME FROM information_schema.COLUMNS "
                       + "WHERE TABLE_SCHEMA='" + args[4] + "' AND TABLE_NAME='" + tb
                       + "' AND (DATA_TYPE='datetime' OR DATA_TYPE='timestamp' OR DATA_TYPE='date') LIMIT 3")) {
                    StringBuilder sb = new StringBuilder();
                    while (p.next()) sb.append(p.getString(1)).append(",");
                    timeCol = sb.toString();
                }
                System.out.println("  " + tb + " | rows~" + rows.get(i)
                        + " | pk=[" + pk + "] | 时间列=[" + timeCol + "]");
            }
        }
    }
}
