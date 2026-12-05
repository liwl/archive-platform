package com.archiver.core.spi;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 表元数据。由方言通过 JDBC DatabaseMetaData 或方言专属视图探测。
 *
 * <p>注意：达梦/金仓的标识符在数据库内部通常被归一化为大写，
 * 本对象保留数据库实际存储的形态，生成 SQL 时统一加引号。
 */
public final class TableMeta {

    private final String schema;
    private final String table;
    private final List<ColumnMeta> columns;
    private final List<String> primaryKeys;
    private final List<IndexMeta> indexes;
    private final boolean partitioned;
    /** 表级附加属性（字符集、排序规则、行格式等），方言专属，缺省为空。 */
    private final Map<String, String> options;

    public TableMeta(String schema, String table, List<ColumnMeta> columns,
                     List<String> primaryKeys, List<IndexMeta> indexes, boolean partitioned) {
        this(schema, table, columns, primaryKeys, indexes, partitioned, Map.of());
    }

    public TableMeta(String schema, String table, List<ColumnMeta> columns,
                     List<String> primaryKeys, List<IndexMeta> indexes, boolean partitioned,
                     Map<String, String> options) {
        this.schema = schema;
        this.table = table;
        this.columns = List.copyOf(columns);
        this.primaryKeys = List.copyOf(primaryKeys);
        this.indexes = List.copyOf(indexes);
        this.partitioned = partitioned;
        this.options = Map.copyOf(options);
    }

    public String schema() { return schema; }
    public String table() { return table; }
    public List<ColumnMeta> columns() { return columns; }
    public List<String> primaryKeys() { return primaryKeys; }
    public List<IndexMeta> indexes() { return indexes; }
    public boolean partitioned() { return partitioned; }

    /** 表级附加属性（字符集、排序规则、行格式等）。 */
    public Map<String, String> options() { return options; }

    /** 取单个表级属性，不存在返回 null。 */
    public String option(String key) { return options.get(key); }

    /** 业务列（排除归档元数据列），用于冷表建表与校验比对。 */
    public List<String> businessColumns() {
        return columns.stream().map(ColumnMeta::name).toList();
    }

    public ColumnMeta column(String name) {
        for (ColumnMeta c : columns) {
            if (c.name().equalsIgnoreCase(name)) return c;
        }
        return null;
    }

    public boolean hasColumn(String name) {
        return column(name) != null;
    }

    /** 单列主键时返回该列名；复合主键或无主键返回 null。 */
    public String singlePrimaryKey() {
        return primaryKeys.size() == 1 ? primaryKeys.get(0) : null;
    }

    /** 是否存在以指定列开头的索引（用于判断能否按时间列高效分片）。 */
    public boolean hasIndexLeading(String columnName) {
        for (IndexMeta idx : indexes) {
            if (!idx.columns().isEmpty() && idx.columns().get(0).equalsIgnoreCase(columnName)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof TableMeta that)) return false;
        return Objects.equals(schema, that.schema) && Objects.equals(table, that.table);
    }

    @Override
    public int hashCode() { return Objects.hash(schema, table); }

    @Override
    public String toString() { return schema + "." + table; }

    /** 列元数据。 */
    public record ColumnMeta(String name, int jdbcType, String typeName, int size,
                             int decimalDigits, boolean nullable, boolean lob) {

        public boolean isNumeric() {
            return switch (jdbcType) {
                case java.sql.Types.TINYINT, java.sql.Types.SMALLINT, java.sql.Types.INTEGER,
                     java.sql.Types.BIGINT, java.sql.Types.NUMERIC, java.sql.Types.DECIMAL,
                     java.sql.Types.REAL, java.sql.Types.FLOAT, java.sql.Types.DOUBLE ->
                        true;
                default -> false;
            };
        }

        public boolean isString() {
            return switch (jdbcType) {
                case java.sql.Types.CHAR, java.sql.Types.VARCHAR, java.sql.Types.LONGVARCHAR,
                     java.sql.Types.NCHAR, java.sql.Types.NVARCHAR, java.sql.Types.LONGNVARCHAR,
                     // CLOB/NCLOB 同样是字符类型：各库把 TEXT 类列报告成什么类型并不统一
                     // （SQLite 把 TEXT 报成 CLOB，MySQL 把 TEXT 报成 LONGVARCHAR），
                     // 漏判会让「时间列是字符串」的风险识别失效
                     java.sql.Types.CLOB, java.sql.Types.NCLOB ->
                        true;
                default -> false;
            };
        }

        public boolean isTimestamp() {
            return switch (jdbcType) {
                case java.sql.Types.TIMESTAMP, java.sql.Types.TIMESTAMP_WITH_TIMEZONE,
                     java.sql.Types.DATE, java.sql.Types.TIME ->
                        true;
                default -> false;
            };
        }
    }

    /** 索引元数据。 */
    public record IndexMeta(String name, List<String> columns, boolean unique, boolean primaryKey) {
        public IndexMeta {
            columns = List.copyOf(columns);
        }
    }
}
