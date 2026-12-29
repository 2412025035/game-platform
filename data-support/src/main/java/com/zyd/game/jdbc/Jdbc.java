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
public final class Jdbc implements SqlExecutor {

    private final DataSource dataSource;

    public Jdbc(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    @Override
    public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
        try (Connection connection = dataSource.getConnection()) {
            return Sql.query(connection, sql, mapper, args);
        } catch (SQLException e) {
            throw translate(sql, e);
        }
    }

    @Override
    public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... args) {
        try (Connection connection = dataSource.getConnection()) {
            return Sql.queryOne(connection, sql, mapper, args);
        } catch (SQLException e) {
            throw translate(sql, e);
        }
    }

    /** 单列 {@code long}；没有行时为空（{@code COUNT(*)} 会返回 0，不会空）。 */
    @Override
    public OptionalLong queryLong(String sql, Object... args) {
        try (Connection connection = dataSource.getConnection()) {
            return Sql.queryLong(connection, sql, args);
        } catch (SQLException e) {
            throw translate(sql, e);
        }
    }

    /** 单列字符串；没有行或该列为 NULL 时为空。 */
    @Override
    public Optional<String> queryString(String sql, Object... args) {
        try (Connection connection = dataSource.getConnection()) {
            return Sql.queryString(connection, sql, args);
        } catch (SQLException e) {
            throw translate(sql, e);
        }
    }

    @Override
    public int update(String sql, Object... args) {
        try (Connection connection = dataSource.getConnection()) {
            return Sql.update(connection, sql, args);
        } catch (SQLException e) {
            throw translate(sql, e);
        }
    }

    /**
     * 执行一条 {@code INSERT} 并返回它产生的自增主键（{@code SELECT LAST_INSERT_ID()}）。
     *
     * <p><b>为什么必须是单独一个方法</b>：{@code LAST_INSERT_ID()} 是<b>连接级</b>状态。
     * 「先 {@link #update}、再 {@link #queryLong} 查 {@code LAST_INSERT_ID()}」用的是两个
     * 不同连接（本类每次调用借一次连接），后一个连接上这个值是 <b>0</b> ——
     * 实测（2026-11-30）：{@code JdbcMailboxStore.insert} 就这么写过，插入成功但返回
     * {@code MailId=0}，而 {@code user_mail.MailId} 是自增主键，于是「邮件写了、拿不到 id」。
     * 那种错误不会抛异常，只会让调用方以为「没写进去」并重发一次。
     *
     * <p><b>不需要显式事务</b>：两次调用在同一条自动提交连接上顺序执行，
     * {@code LAST_INSERT_ID()} 取的是<b>本连接最近一次</b>插入的自增值，不会被别的连接干扰。
     *
     * @param sql  带占位符的 INSERT
     * @param args 按位置绑定的参数
     * @return 自增主键；驱动/表不支持时返回 0（调用方应当把它当失败）
     */
    public long insertAndReturnId(String sql, Object... args) {
        try (Connection connection = dataSource.getConnection()) {
            Sql.update(connection, sql, args);
            return Sql.queryLong(connection, "SELECT LAST_INSERT_ID()", new Object[0]).orElse(0L);
        } catch (SQLException e) {
            throw translate(sql, e);
        }
    }

    @Override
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
     * {@code docs/reference/database-schema.md} 与 {@code docs/reference/storage-modes.md}。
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
