package com.zyd.game.jdbc;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

import javax.sql.DataSource;

/**
 * JDBC 操作的入口：<b>非事务方法各取一条连接，事务走 {@link #inTransaction}</b>。
 *
 * <p><b>典型用法</b>：
 * <pre>{@code
 * Jdbc jdbc = new Jdbc(dataSource);
 * Optional<Long> revision = jdbc.queryLong("SELECT Revision FROM t WHERE Purpose = ?", purpose);
 * PublishResult result = jdbc.inTransaction(tx -> {
 *     long current = tx.queryLong("SELECT Revision FROM t WHERE Purpose = ? FOR UPDATE", purpose).orElse(0L);
 *     tx.update("UPDATE t SET Revision = ? WHERE Purpose = ?", current + 1, purpose);
 *     return PublishResult.published(current + 1, 1L);
 * });
 * }</pre>
 *
 * <p><b>为什么把事务做成回调</b>：手写 {@code setAutoCommit(false) + commit + rollback + 归还连接}
 * 在每条失败路径上都要写对，漏一处就是「连接带着未提交事务回到池里」——现象是下一次使用者
 * 看到别人的未提交数据，或者池耗尽。回调只有一条提交路径、一条回滚路径。
 *
 * <p><b>异常</b>：{@link SQLException} 翻成 {@link DataAccessException}；
 * 业务异常原样抛出；两者都先回滚。
 *
 * <p><b>并发</b>：无状态，可共享（连接由 {@link DataSource} 提供）。
 */
public final class Jdbc {

    private final DataSource dataSource;

    public Jdbc(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
        try (Connection connection = dataSource.getConnection()) {
            return Sql.query(connection, sql, mapper, args);
        } catch (SQLException e) {
            throw translate(sql, e);
        }
    }

    public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... args) {
        try (Connection connection = dataSource.getConnection()) {
            return Sql.queryOne(connection, sql, mapper, args);
        } catch (SQLException e) {
            throw translate(sql, e);
        }
    }

    /** 单列 {@code long}；没有行时为空（{@code COUNT(*)} 会返回 0，不会空）。 */
    public OptionalLong queryLong(String sql, Object... args) {
        try (Connection connection = dataSource.getConnection()) {
            return Sql.queryLong(connection, sql, args);
        } catch (SQLException e) {
            throw translate(sql, e);
        }
    }

    /** 单列字符串；没有行或该列为 NULL 时为空。 */
    public Optional<String> queryString(String sql, Object... args) {
        try (Connection connection = dataSource.getConnection()) {
            return Sql.queryString(connection, sql, args);
        } catch (SQLException e) {
            throw translate(sql, e);
        }
    }

    public int update(String sql, Object... args) {
        try (Connection connection = dataSource.getConnection()) {
            return Sql.update(connection, sql, args);
        } catch (SQLException e) {
            throw translate(sql, e);
        }
    }

    public int[] batch(String sql, List<Object[]> batchArgs) {
        try (Connection connection = dataSource.getConnection()) {
            return Sql.batch(connection, sql, batchArgs);
        } catch (SQLException e) {
            throw translate(sql, e);
        }
    }

    /**
     * 在一个事务里执行 {@code work}：成功提交、抛异常回滚，最后恢复 {@code autoCommit} 并归还连接。
     *
     * <p><b>只给非游戏服角色用</b>（受控发布角色 / GM / 离线批处理）。游戏服
     * （{@code mainserver}）对每条 SQL 的延迟都敏感，不要在里面开事务 —— 那里的原子性优先用
     * 单条 SQL（{@code ON DUPLICATE KEY UPDATE} / 条件更新）解决。理由与判据见
     * {@code .github/copilot-instructions.md} §八。
     *
     * <p><b>只包写，不包读</b>：版本类数据写入后不可变，读不需要事务
     * （多两个往返换不到一致性收益）。
     *
     * @throws DataAccessException 事务内出现 {@link SQLException}
     */
    public <T> T inTransaction(TransactionWork<T> work) {
        Objects.requireNonNull(work, "work");
        Connection connection = null;
        boolean autoCommit = true;
        try {
            connection = dataSource.getConnection();
            autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                T result = work.apply(new Tx(connection));
                connection.commit();
                return result;
            } catch (SQLException e) {
                rollbackQuietly(connection);
                throw translate("<commit>", e);
            } catch (RuntimeException e) {
                rollbackQuietly(connection);
                throw e;
            }
        } catch (SQLException e) {
            rollbackQuietly(connection);
            throw translate("<begin>", e);
        } finally {
            restoreAutoCommit(connection, autoCommit);
            closeQuietly(connection);
        }
    }

    static DataAccessException translate(String sql, SQLException cause) {
        return new DataAccessException(
                "SQL 执行失败：SQLState=" + cause.getSQLState() + "，errorCode=" + cause.getErrorCode()
                        + " - " + cause.getMessage() + "；sql=" + DataAccessException.snippet(sql),
                sql, cause.getSQLState(), cause.getErrorCode(), cause);
    }

    private static void rollbackQuietly(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            connection.rollback();
        } catch (SQLException ignored) {
            // 回滚失败没有补救动作；原异常更重要，不能把它盖掉。
        }
    }

    private static void restoreAutoCommit(Connection connection, boolean autoCommit) {
        if (connection == null) {
            return;
        }
        try {
            connection.setAutoCommit(autoCommit);
        } catch (SQLException ignored) {
            // 连接即将归还连接池；池在归还时通常会重置状态。
        }
    }

    private static void closeQuietly(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        } catch (SQLException ignored) {
            // 关闭失败时没有补救动作（连接池通常自己会处理泄漏）。
        }
    }
}
