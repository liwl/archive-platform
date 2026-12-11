package com.archiver.core.dialect;

import com.archiver.core.spi.DbDialect;
import com.archiver.core.spi.TableMeta;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Types;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** 冷表 DDL 必须保留源表的长度、精度和小数位，不能退化成裸类型名。 */
class DdlTypePreservationTest {

    private TableMeta meta(String charType, String numericType, String timeType, String lobType) {
        List<TableMeta.ColumnMeta> cols = List.of(
                new TableMeta.ColumnMeta("C1", Types.VARCHAR, charType, 40, 0, false, false),
                new TableMeta.ColumnMeta("C2", Types.NUMERIC, numericType, 19, 4, true, false),
                new TableMeta.ColumnMeta("C3", Types.TIMESTAMP, timeType, 26, 6, false, false),
                new TableMeta.ColumnMeta("C4", Types.CLOB, lobType, 4000, 0, true, true));
        return new TableMeta("S", "T", cols, List.of("C1"), List.of(), false);
    }

    private String ddl(DbDialect dialect, TableMeta meta) {
        return dialect.buildCreateColdTableSql(meta, "COLD", "T", dialect.extraColumnDefinitions());
    }

    @Test
    @DisplayName("X-01 Oracle 族（金仓/OB Oracle 模式）保留长度与精度")
    void oracleFamilyPreservesTypeDetails() {
        String sql = ddl(new OceanBaseDialect(true),
                meta("VARCHAR", "NUMBER", "TIMESTAMP", "CLOB"));

        assertTrue(sql.contains("\"C1\" VARCHAR(40)"), sql);
        assertTrue(sql.contains("\"C2\" NUMBER(19,4)"), sql);
        assertTrue(sql.contains("\"C3\" TIMESTAMP(6)"), sql);
        assertTrue(sql.contains("\"C4\" CLOB"), sql);
    }

    @Test
    @DisplayName("X-02 PostgreSQL 保留 VARCHAR 长度、NUMERIC 精度和时间精度")
    void postgresPreservesTypeDetails() {
        String sql = ddl(new PostgresDialect(),
                meta("VARCHAR", "NUMERIC", "TIMESTAMP", "TEXT"));

        assertTrue(sql.contains("\"C1\" VARCHAR(40)"), sql);
        assertTrue(sql.contains("\"C2\" NUMERIC(19,4)"), sql);
        assertTrue(sql.contains("\"C3\" TIMESTAMP(6)"), sql);
    }

    @Test
    @DisplayName("X-03 MySQL 时间精度跟随源列，不再固定写 DATETIME(3)")
    void mysqlPreservesTimePrecision() {
        String sql = ddl(new MySqlDialect(),
                meta("VARCHAR", "DECIMAL", "DATETIME", "LONGTEXT"));

        assertTrue(sql.contains("`C1` VARCHAR(40)"), sql);
        assertTrue(sql.contains("`C3` DATETIME(6)"), sql);
    }
}
