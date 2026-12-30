package com.zyd.game.jdbc;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;

/**
 * {@link SqlTransactionRunner} 的 JDBC 实现：事务走 {@link Jdbc#inTransaction(TransactionWork)}，
 * 其余读写直接委托给同一个 {@link Jdbc}。
 */
public final class JdbcTransactionRunner implements SqlTransactionRunner {

    private final Jdbc jdbc;

    public JdbcTransactionRunner(Jdbc jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    }

    @Override
    public <T> T inTransaction(Function<SqlExecutor, T> work) {
        Objects.requireNonNull(work, "work");
        return jdbc.inTransaction(tx -> work.apply(tx));
    }

    @Override
    public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
        return jdbc.query(sql, mapper, args);
    }

    @Override
    public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... args) {
        return jdbc.queryOne(sql, mapper, args);
    }

    @Override
    public OptionalLong queryLong(String sql, Object... args) {
        return jdbc.queryLong(sql, args);
    }

    @Override
    public Optional<String> queryString(String sql, Object... args) {
        return jdbc.queryString(sql, args);
    }

    @Override
    public int update(String sql, Object... args) {
        return jdbc.update(sql, args);
    }

    @Override
    public int[] batch(String sql, List<Object[]> batchArgs) {
        return jdbc.batch(sql, batchArgs);
    }
}
