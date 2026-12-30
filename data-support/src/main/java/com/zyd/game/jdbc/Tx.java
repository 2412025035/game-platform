package com.zyd.game.jdbc;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * 事务内的操作句柄：<b>所有方法都复用同一个连接</b>。
 *
 * <p><b>为什么必须用这个对象而不是 {@link Jdbc}</b>：{@link Jdbc} 每次调用取一条新连接；
 * 在事务里用它等于换了一条连接 —— {@code SELECT ... FOR UPDATE} 锁不到目标行、写进去的数据也不随事务回滚。
 * 这是最难查的一类错（不报错、只是语义不对），所以事务只通过回调交出 {@code Tx}，不给「顺手用外层 Jdbc」的机会。
 *
 * <p><b>它不负责提交/回滚</b>：边界由 {@link Jdbc#inTransaction} 统一处理 ——
 * 让调用方自己 commit，迟早会出现「一半提交一半没提交」。
 *
 * <p><b>并发</b>：一个实例只属于一次事务、一个线程，不要跨线程传递。
 */
public final class Tx implements SqlExecutor {

    private final Connection connection;

    Tx(Connection connection) {
        this.connection = Objects.requireNonNull(connection, "connection");
    }

    public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
        try {
            return Sql.query(connection, sql, mapper, args);
        } catch (SQLException e) {
            throw Jdbc.translate(sql, e);
        }
    }

    public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... args) {
        try {
            return Sql.queryOne(connection, sql, mapper, args);
        } catch (SQLException e) {
            throw Jdbc.translate(sql, e);
        }
    }

    /** 单列 {@code long}（{@code COUNT(*)}/{@code MAX(...)} 这类）；没有行时为空。 */
    public OptionalLong queryLong(String sql, Object... args) {
        try {
            return Sql.queryLong(connection, sql, args);
        } catch (SQLException e) {
            throw Jdbc.translate(sql, e);
        }
    }

    /** 单列字符串；没有行时为空，行内为 NULL 时也是空（两者在业务上通常同义，需要区分就别用这个方法）。 */
    public Optional<String> queryString(String sql, Object... args) {
        try {
            return Sql.queryString(connection, sql, args);
        } catch (SQLException e) {
            throw Jdbc.translate(sql, e);
        }
    }

    /** 单条更新/插入/删除，返回受影响行数。 */
    public int update(String sql, Object... args) {
        try {
            return Sql.update(connection, sql, args);
        } catch (SQLException e) {
            throw Jdbc.translate(sql, e);
        }
    }

    /** 批量执行（同一 SQL，多组参数）。 */
    public int[] batch(String sql, List<Object[]> batchArgs) {
        try {
            return Sql.batch(connection, sql, batchArgs);
        } catch (SQLException e) {
            throw Jdbc.translate(sql, e);
        }
    }
}
