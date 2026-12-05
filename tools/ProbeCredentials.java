import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Properties;

/**
 * 真机探针的<b>统一凭据入口</b>。
 *
 * <p><b>为什么需要它</b>：探针脚本直接连生产库验证，
 * 若把账号口令写在源码里，一旦仓库公开（GitHub 等），
 * 凭据会随 git 历史永久泄露 —— 而且删除文件也救不回来，
 * 因为旧提交里仍然能翻出来。
 *
 * <p>因此所有真机探针一律从这里取凭据，源码里只留环境变量名。
 *
 * <p><b>环境变量</b>：
 * <ul>
 *   <li>{@code ARCHIVE_PROBE_HOST} —— 主机，默认 {@code 127.0.0.1}；</li>
 *   <li>{@code ARCHIVE_PROBE_PORT} —— 端口，默认 {@code 3306}；</li>
 *   <li>{@code ARCHIVE_PROBE_USER} —— 账号，默认 {@code root}；</li>
 *   <li>{@code ARCHIVE_PROBE_PWD}  —— 口令，<b>无默认值，必须显式提供</b>；</li>
 *   <li>{@code ARCHIVE_PROBE_DB}   —— 库名，默认 {@code itmsv2alarmforward}。</li>
 * </ul>
 */
public final class ProbeCredentials {

    private ProbeCredentials() {}

    /** 口令：必须由环境变量提供，绝不给默认值。 */
    public static String password() {
        String pwd = System.getenv("ARCHIVE_PROBE_PWD");
        if (pwd == null || pwd.isBlank()) {
            throw new IllegalStateException(
                    "缺少环境变量 ARCHIVE_PROBE_PWD（数据库口令）。"
                            + "为避免凭据随代码泄露，源码中不提供默认口令，请显式设置后重试。");
        }
        return pwd;
    }

    public static String host() {
        return env("ARCHIVE_PROBE_HOST", "127.0.0.1");
    }

    public static int port() {
        return Integer.parseInt(env("ARCHIVE_PROBE_PORT", "3306"));
    }

    public static String user() {
        return env("ARCHIVE_PROBE_USER", "root");
    }

    public static String database() {
        return env("ARCHIVE_PROBE_DB", "itmsv2alarmforward");
    }

    /** MySQL 连接串（含时区与公钥获取参数，与方言的时间文本绑定语义配套）。 */
    public static String jdbcUrl() {
        return jdbcUrl(database());
    }

    public static String jdbcUrl(String db) {
        return "jdbc:mysql://" + host() + ":" + port() + "/" + db
                + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
                + "&allowPublicKeyRetrieval=true&useSSL=false";
    }

    /** 打开一个已带凭据的连接。 */
    public static Connection connect(String db) throws Exception {
        Properties props = new Properties();
        props.setProperty("user", user());
        props.setProperty("password", password());
        return DriverManager.getConnection(jdbcUrl(db), props);
    }

    /** 打开一个已带凭据的连接（默认库）。 */
    public static Connection connect() throws Exception {
        return connect(database());
    }

    private static String env(String name, String def) {
        String v = System.getenv(name);
        return (v == null || v.isBlank()) ? def : v.trim();
    }
}
