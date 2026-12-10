package com.zyd.game.gm.tablerefresh;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.zyd.game.jdbc.Jdbc;

/**
 * <b>读目标表的真实结构</b>（{@code information_schema}）：列名、是否可空、默认值、是否自增。
 *
 * <h2>为什么要读库而不是从配置里写死列</h2>
 * 每个活动的参数表字段数量都不一样，且在活动迭代中会加列。列清单写死了，
 * 第一次加列就会「文件里有新列、程序不知道」——而表现是<b>静默丢列</b>。
 * 读 {@code information_schema} 只有一处事实来源（数据库自己）。
 *
 * <h2>为什么用 {@code TABLE_SCHEMA = DATABASE()}</h2>
 * 表名与库名分开配时容易扑空（配了 A 库、表在 B 库）。用连接自身的库作为范围，
 * 与 {@code db/schema/*.sql} 的「目标库由连接决定」是同一条约定。
 *
 * <p><b>并发</b>：无状态（{@link Jdbc} 无状态），可共享。
 */
public final class TargetTableSchema {

    /** 一列的结构。 */
    public record Column(String name, String dataType, boolean nullable,
                         boolean hasDefault, boolean autoIncrement) {

        /** 这一列在整表替换时是否必须由文件提供。 */
        public boolean required() {
            return !nullable && !hasDefault && !autoIncrement;
        }
    }

    /** 一张表的结构。 */
    public record Table(String name, List<Column> columns) {

        public Table {
            columns = List.copyOf(columns);
        }

        /** 按小写列名索引（MySQL 列名不区分大小写，但文件里的大小写可能不同）。 */
        public Map<String, Column> byLowerCaseName() {
            Map<String, Column> map = new LinkedHashMap<String, Column>(columns.size() * 2);
            for (Column column : columns) {
                map.put(column.name().toLowerCase(java.util.Locale.ROOT), column);
            }
            return map;
        }

        /** 必填列（NOT NULL 且无默认值、非自增）。 */
        public List<Column> requiredColumns() {
            List<Column> required = new ArrayList<Column>();
            for (Column column : columns) {
                if (column.required()) {
                    required.add(column);
                }
            }
            return required;
        }
    }

    private static final String SELECT_COLUMNS =
            "SELECT COLUMN_NAME, DATA_TYPE, IS_NULLABLE, COLUMN_DEFAULT, EXTRA"
                    + " FROM information_schema.COLUMNS"
                    + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?"
                    + " ORDER BY ORDINAL_POSITION";

    private final Jdbc jdbc;

    public TargetTableSchema(Jdbc jdbc) {
        if (jdbc == null) {
            throw new IllegalArgumentException("jdbc 不能是 null");
        }
        this.jdbc = jdbc;
    }

    /**
     * 读一张表的结构。
     *
     * @param table 物理表名
     * @return 表结构
     * @throws IllegalStateException 表不存在，或读到的列集合为空（多半是库选错了）
     */
    public Table read(String table) {
        List<Column> columns = jdbc.query(SELECT_COLUMNS,
                resultSet -> new Column(
                        resultSet.getString(1),
                        resultSet.getString(2),
                        "YES".equalsIgnoreCase(resultSet.getString(3)),
                        resultSet.getString(4) != null,
                        resultSet.getString(5) != null
                                && resultSet.getString(5).toLowerCase(java.util.Locale.ROOT)
                                .contains("auto_increment")),
                table);
        if (columns.isEmpty()) {
            throw new IllegalStateException("目标库里没有表 " + table
                    + "（检查 gm.table-reload.jdbc.url 指向的库，以及表名大小写）");
        }
        return new Table(table, columns);
    }

    /**
     * 校验「文件里的列」与「表里的列」，返回按表顺序排列的「文件列 → 表列」映射。
     *
     * <p>三条规则（每条都对应一次会静默出错的事故）：
     * <ul>
     * <li>文件里的列在表里不存在 → <b>报错</b>（拼错的列名会让那一列永远写不进去，
     * 而写入本身成功）；</li>
     * <li>表的必填列（NOT NULL 且无默认值、非自增）没出现在文件里 → <b>报错</b>
     * （否则这行要么插入失败、要么被填上一个不该有的默认值）；</li>
     * <li>大小写：文件与表按<b>小写</b>匹配，写入时用<b>表里的真实列名</b>
     * （MySQL 列名不区分大小写，但拼 SQL 时统一用真实名，日志里才对得上）。
     * 同一列在文件里出现两种大小写 → 报错（那是导出侧重名了）。</li>
     * </ul>
     *
     * @param schema      表结构
     * @param fileColumns 文件里的列（顺序保留）
     * @return 按文件列顺序排列的「表里的真实列」
     * @throws IllegalArgumentException 上面三条规则被违反
     */
    public static List<Column> mapColumns(Table schema, List<String> fileColumns) {
        Map<String, Column> byLower = schema.byLowerCaseName();
        Set<String> seen = new LinkedHashSet<String>();
        List<Column> mapped = new ArrayList<Column>(fileColumns.size());
        List<String> unknown = new ArrayList<String>();
        for (String fileColumn : fileColumns) {
            String lower = fileColumn.toLowerCase(java.util.Locale.ROOT);
            if (!seen.add(lower)) {
                throw new IllegalArgumentException("文件里重复出现列 " + fileColumn
                        + "（同一列的不同大小写也算重复）");
            }
            Column column = byLower.get(lower);
            if (column == null) {
                unknown.add(fileColumn);
                continue;
            }
            mapped.add(column);
        }
        if (!unknown.isEmpty()) {
            Set<String> known = new LinkedHashSet<String>();
            for (Column column : schema.columns()) {
                known.add(column.name());
            }
            throw new IllegalArgumentException("目标表 " + schema.name() + " 里没有这些列：" + unknown
                    + "（表里现有列：" + known + "；拼错的列会让那一列永远写不进去）");
        }
        List<String> missing = new ArrayList<String>();
        for (Column column : schema.requiredColumns()) {
            if (!seen.contains(column.name().toLowerCase(java.util.Locale.ROOT))) {
                missing.add(column.name());
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("文件缺必填列 " + missing
                    + "（这些列在表里是 NOT NULL 且无默认值、非自增）");
        }
        return mapped;
    }
}
