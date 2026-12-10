package com.zyd.game.gameserver.zone.merge;

import java.util.List;

/**
 * <b>迁移器共用的 SQL 片段拼装</b>（包内可见）。
 *
 * <h2>为什么把标识符校验放在这里</h2>
 * 表名来自 {@link ZoneMergeParticipant}（登记期已校验），但<b>列名</b>来自各迁移器的构造参数
 * （{@code ZoneId} / {@code Key} / {@code Counter} 之类），是直接拼进 SQL 的。
 * 这些值不是用户输入，但「配置里多一个分号」就会把 SQL 变成两条语句 ——
 * 所以在拼装前统一校验一次，失败信息里带上是哪个参数（{@code owner}）。
 *
 * <p><b>只允许 ASCII 标识符</b>：中文列名在 MySQL 里要靠反引号，而反引号会让
 * 「表名/列名必须全小写下划线」的约定失效，也容易被拼进不该拼的地方。
 *
 * <p><b>并发</b>：纯静态方法，无状态。
 */
final class ZoneMergeSqls {

    private ZoneMergeSqls() {
    }

    /** 校验一个 SQL 标识符（表名或列名）。 */
    static String identifier(String name, String owner) {
        if (name == null || !name.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new IllegalArgumentException("<" + owner + "> 非法的 SQL 标识符：'" + name
                    + "'（只允许 ASCII 字母/数字/下划线，且不以数字开头）");
        }
        return name;
    }

    /** {@code INSERT INTO t (c1, c2) VALUES (?, ?)}。 */
    static String insertSql(String table, List<String> columns) {
        StringBuilder sql = new StringBuilder("INSERT INTO ").append(table).append(" (");
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append(columns.get(i));
        }
        sql.append(") VALUES (");
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append('?');
        }
        return sql.append(')').toString();
    }

    /** {@code c1 = ? AND c2 = ?}。 */
    static String equalsConjunction(List<String> columns) {
        StringBuilder sql = new StringBuilder();
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                sql.append(" AND ");
            }
            sql.append(columns.get(i)).append(" = ?");
        }
        return sql.toString();
    }
}
