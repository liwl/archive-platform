package com.archiver.core.dialect;

import com.archiver.core.spi.DbDialect;
import com.archiver.core.spi.TableMeta;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Types;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 达梦方言回归测试。
 *
 * <p>每一条断言都对应达梦真机上真实报过的错，防止把会炸的 SQL 改回去。
 */
class DmDialectTest {

    private final DmDialect dialect = new DmDialect();

    private TableMeta meta() {
        List<TableMeta.ColumnMeta> cols = List.of(
                new TableMeta.ColumnMeta("编码", Types.VARCHAR, "VARCHAR", 40, 0, false, false),
                new TableMeta.ColumnMeta("开始时间", Types.TIMESTAMP, "TIMESTAMP", 26, 6, false, false),
                new TableMeta.ColumnMeta("备注信息", Types.CLOB, "CLOB", 4000, 0, true, true));
        return new TableMeta("ITMS", "实体_状态_历史", cols, List.of("编码"), List.of(), false);
    }

    @Test
    @DisplayName("D-01 SET_DIFF 的 MINUS 投影不得包含 CLOB 列")
    void setDiffExcludesLobColumns() {
        List<DbDialect.SqlStatement> stmts = dialect.buildVerifySetDiffSqls(
                meta(), "ITMS", "实体_状态_历史_g1",
                List.of("编码", "开始时间", "备注信息"),
                "\"编码\" BETWEEN ? AND ?", "\"ARCHIVE_BATCH_ID\" = ?");

        assertEquals(2, stmts.size());
        for (DbDialect.SqlStatement st : stmts) {
            assertFalse(st.sql().contains("\"备注信息\""),
                    "CLOB 列进入 MINUS 会触发达梦 -6116 无法比较的数据类型: " + st.sql());
            assertTrue(st.sql().contains("\"编码\""), "主键列必须保留在差集投影中");
            assertTrue(st.sql().contains("\"开始时间\""), "可比较的时间列应保留");
            assertTrue(st.sql().contains("MINUS"));
        }
    }

    @Test
    @DisplayName("D-02 冷表 DDL 保留源表的长度、精度和小数位")
    void coldTableDdlPreservesSourceTypeDetails() {
        List<TableMeta.ColumnMeta> cols = List.of(
                new TableMeta.ColumnMeta("编码", Types.VARCHAR, "VARCHAR", 40, 0, false, false),
                new TableMeta.ColumnMeta("数值", Types.NUMERIC, "NUMBER", 19, 4, true, false),
                new TableMeta.ColumnMeta("开始时间", Types.TIMESTAMP, "TIMESTAMP", 26, 6, false, false),
                new TableMeta.ColumnMeta("备注信息", Types.CLOB, "CLOB", 4000, 0, true, true));
        TableMeta meta = new TableMeta("ITMS", "实体_状态_历史", cols, List.of("编码"), List.of(), false);

        String ddl = dialect.buildCreateColdTableSql(meta, "ITMS", "实体_状态_历史_g1",
                dialect.extraColumnDefinitions());

        assertTrue(ddl.contains("\"编码\" VARCHAR(40) NOT NULL"),
                "VARCHAR 必须带源表长度: " + ddl);
        assertTrue(ddl.contains("\"数值\" NUMBER(19,4)"),
                "数值列必须带源表精度和小数位: " + ddl);
        assertTrue(ddl.contains("\"开始时间\" TIMESTAMP(6) NOT NULL"),
                "时间列必须保留小数秒精度: " + ddl);
        assertTrue(ddl.contains("\"备注信息\" CLOB"), "大字段不应拼出无意义的长度: " + ddl);
    }
}
