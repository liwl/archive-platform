import com.archiver.core.dialect.MySqlDialect;
import com.archiver.core.spi.DbDialect;
import com.archiver.core.spi.TableMeta;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 用平台自身的 MySQL 方言对目标库做<b>只读</b>校验：
 * 元数据探测、SQL 生成、EXPLAIN 计划验证。不执行任何 DML。
 */
public class ProbeDialect {
    public static void main(String[] args) throws Exception {
        String url = "jdbc:mysql://" + args[0] + ":" + args[1] + "/" + args[4]
                + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai";
        String schema = args[4];
        String table = args[5];

        try (Connection c = DriverManager.getConnection(url, args[2], args[3])) {
            MySqlDialect d = new MySqlDialect();

            System.out.println("== 1. 方言元数据探测（走 AbstractDialect.inspect）==");
            TableMeta meta = d.inspect(c, schema, table);
            System.out.println("   表: " + meta.schema() + "." + meta.table());
            System.out.println("   业务列: " + meta.businessColumns());
            System.out.println("   主键: " + meta.primaryKeys());
            System.out.println("   索引: " + meta.indexes());
            System.out.println("   分区表: " + meta.partitioned());

            String pk = meta.singlePrimaryKey();
            String timeCol = "CreatedAt";
            List<String> cols = meta.businessColumns();

            System.out.println("== 2. 引擎生成的复制 SQL ==");
            String where = d.quoteIdentifier(pk) + " BETWEEN ? AND ? AND "
                    + d.quoteIdentifier(timeCol) + " < ?";
            List<DbDialect.SqlStatement> ups = d.buildUpsertCopySql(meta, "arc_cold", table, cols,
                    d.extraColumnNames(), where);
            for (DbDialect.SqlStatement s : ups) {
                System.out.println(s.sql());
                System.out.println("   参数组: " + s.plan().groups());
            }

            System.out.println("== 3. 引擎生成的校验 SQL（双向差集）==");
            for (DbDialect.SqlStatement s : d.buildVerifySetDiffSqls(meta, "arc_cold", table, cols, where, where)) {
                System.out.println(s.sql());
                System.out.println("   参数组: " + s.plan().groups());
            }

            System.out.println("== 4. 引擎生成的删除 SQL ==");
            String del = d.buildDeleteSql(meta, where);
            System.out.println(del);

            System.out.println("== 5. EXPLAIN 校验语法（只计划，不执行）==");
            // 5.1 复制语句的 SELECT 部分
            String inner = "SELECT " + String.join(", ", cols.stream().map(d::quoteIdentifier).toList())
                    + " FROM " + d.qualify(schema, table) + " WHERE " + where;
            explain(c, "EXPLAIN " + inner, 1, 25);
            // 5.2 删除语句
            explain(c, "EXPLAIN " + del, 1, 25);
            // 5.3 计数校验
            explain(c, "EXPLAIN SELECT COUNT(*) FROM " + d.qualify(schema, table) + " WHERE " + where, 1, 25);

            System.out.println("== 6. 冷表结构 DDL（仅打印，不执行）==");
            System.out.println(d.buildCreateColdTableSql(meta, "arc_cold", table, d.extraColumnDefinitions()));
        }
    }

    static void explain(Connection c, String sql, Object... params) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    System.out.println("   OK  " + rs.getString(1).substring(0, Math.min(90, rs.getString(1).length()))
                            + " …  rows=" + rs.getLong("rows") + " extra=" + rs.getString("Extra"));
                }
            }
        } catch (Exception e) {
            System.out.println("   FAIL " + sql.substring(0, Math.min(70, sql.length()))
                    + " → " + e.getMessage());
        }
    }
}
