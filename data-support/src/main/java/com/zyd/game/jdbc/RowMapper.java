package com.zyd.game.jdbc;

import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * 一行结果 → 一个对象。
 *
 * <p><b>为什么用列序号而不是列名</b>：列名在 {@code SELECT *} 与 JOIN 下会重名，而且改名不会报错
 * （只会取到另一列）；序号至少在列顺序变化时会立刻在用例里露出来。SQL 写在哪、列顺序就在哪。
 *
 * @param <T> 目标类型
 */
@FunctionalInterface
public interface RowMapper<T> {

    T map(ResultSet resultSet) throws SQLException;
}
