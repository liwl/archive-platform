import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Properties;

/**
 * 只读探针：按「当前时刻 − 保留期」重算水位线，统计真机热表里
 * <b>还有多少行已越过新水位线但尚未归档</b>。
 *
 * <p>用于验证滚动水位线在真机上的实际效果：
 * 上一轮归档结束后，旧水位线以下的行已被搬走；
 * 新水位线比旧水位线晚（推进了「距上次执行的时间」），
 * 落在这段差值里的行就是「这一轮新变老、应该被搬走」的数据。
 *
 * <p>密码从环境变量 {@code ARCHIVE_PROBE_PWD} 读取，不落在源码里。
 */
public class ProbeRollingGain {

    public static void main(String[] args) throws Exception {
        String table = args.length > 0 ? args[0] : "实体_状态_历史";
        String timeCol = args.length > 1 ? args[1] : "开始时间";
        int retentionDays = args.length > 2 ? Integer.parseInt(args[2]) : 90;
        // 旧水位线（上一轮实际生效的）
        String oldCutoff = args.length > 3 ? args[3] : "2026-09-06 18:21:10";

        // 新水位线 = 执行时刻 − 保留期
        LocalDateTime newCutoff = LocalDateTime.now().minusDays(retentionDays);
        String fmt = "yyyy-MM-dd HH:mm:ss";
        String newCutoffStr = newCutoff.format(DateTimeFormatter.ofPattern(fmt));

        try (Connection conn = ProbeCredentials.connect("itmsv2cnpc")) {
            System.out.println("保留期 = " + retentionDays + " 天");
            System.out.println("旧水位线（上一轮生效）= " + oldCutoff);
            System.out.println("新水位线（本轮将重算）= " + newCutoffStr);
            System.out.println();

            count(conn, table, timeCol, "< ?", oldCutoff, "旧水位线以下的行（上一轮已搬走）");
            count(conn, table, timeCol, "< ?", newCutoffStr, "新水位线以下的行");
            countBetween(conn, table, timeCol, oldCutoff, newCutoffStr,
                    "旧、新水位线之间（这一轮新变老）");

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*), MIN(`" + timeCol + "`), MAX(`" + timeCol + "`) FROM `"
                            + table + "`")) {
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        System.out.println("热表总行数 = " + rs.getLong(1)
                                + "，时间跨度 " + rs.getString(2) + " ~ " + rs.getString(3));
                    }
                }
            }
        }
    }

    private static void count(Connection conn, String table, String timeCol, String op,
                              String a, String label) throws Exception {
        String sql = "SELECT COUNT(*) FROM `" + table + "` WHERE `" + timeCol + "` " + op;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, a);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    System.out.println(label + " = " + rs.getLong(1));
                }
            }
        }
    }

    /** 统计 [lower, upper) 区间的行数：这正是「这一轮新变老」的数据量。 */
    private static void countBetween(Connection conn, String table, String timeCol,
                                     String lower, String upper, String label) throws Exception {
        String sql = "SELECT COUNT(*) FROM `" + table + "` WHERE `" + timeCol + "` >= ? AND `"
                + timeCol + "` < ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, lower);
            ps.setString(2, upper);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    System.out.println(label + " = " + rs.getLong(1));
                }
            }
        }
    }
}
