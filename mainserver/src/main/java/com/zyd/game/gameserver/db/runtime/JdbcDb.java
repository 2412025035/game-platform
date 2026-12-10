package com.zyd.game.gameserver.db.runtime;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;

import javax.sql.DataSource;

/**
 * {@link Db} 的实现：<b>一个库 = 一个 {@link DataSource}（连接池）</b>，每条 SQL 自己借连接、用完归还。
 *
 * <p><b>为什么直接用 JDBC 而不复用 {@code data-support} 的 {@code Jdbc}</b>：这一层的 API 是
 * 「把 {@code ResultSet} 交给回调」({@link RowVisitor} / {@link ResultSetConvertor})，
 * 而 {@code Jdbc} 只暴露 {@code RowMapper}（一次性映射成对象），拿不到游标。
 * 上层（DAO）用的就是游标式 API，所以这里按 JDBC 写更直接。
 *
 * <p><b>并发</b>：无可变状态；{@link DataSource} 线程安全（Hikari），每条调用独立借还连接。
 *
 * <p><b>失败语义</b>：{@link SQLException} 一律包成 {@link IllegalStateException}，
 * 消息带库名与 SQL 文本、<b>不带参数值</b>（参数里可能有玩家数据）。不返回空集合、不吞异常。
 *
 * <p><b>事务</b>：本类<b>不开显式事务</b>（游戏服约定，见仓库规则 §八）——
 * 单语句走连接默认的自动提交。
 *
 * <p><b>库名（catalog）在每次借连接时下发，不在建池时下发</b>：多个逻辑库常常共用一个
 * 物理库的连接池（见 {@code ConnPoolSpec#equals} 的说明），而它们的库名各不相同。若把
 * {@code catalog} 写进池配置，谁最后建池谁决定库名 —— 其余库的 {@code SELECT DATABASE()}
 * 会指向别的库。外部实现也是在 {@code getConnection} 里 {@code setCatalog(realName)}，
 * 本类照同一语义做。{@code catalog} 为空时不调用（{@code JdbcDbTest} 那种直连用例走 URL 里的库名）。
 *
 * <p><b>云数据库代理</b>：{@code catalog} 非空时，若连接的当前库名已经是目标库，则<b>不再</b>
 * {@code setCatalog}（省一次代理往返与会话 pinning）；若 URL 本身已带同一个库名，
 * {@link DbManager} 会把 {@code catalog} 传成 {@code null}，同样一次都不下发
 * （见 {@link JdbcUrlCatalog}）。
 */
public final class JdbcDb implements Db {

    private final String name;
    private final String catalog;
    private final DataSource dataSource;

    /** 无库名版本：库名由 URL 决定（用例里的 {@code DriverManagerDataSource} 就是这种）。 */
    public JdbcDb(String name, DataSource dataSource) {
        this(name, null, dataSource);
    }

    /**
     * @param catalog 本逻辑库的真实库名；非空时每次借到连接都 {@code setCatalog}。
     *                <b>不要把库名放进池配置</b> —— 池是多个逻辑库共用的。
     */
    public JdbcDb(String name, String catalog, DataSource dataSource) {
        if (dataSource == null) {
            throw new IllegalArgumentException("<JdbcDb> dataSource 不能为 null：db=" + name);
        }
        this.name = name;
        this.catalog = catalog;
        this.dataSource = dataSource;
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public int executeCommand(String sql) {
        return executeCommand(sql, (Object[]) null);
    }

    @Override
    public int executeCommand(String sql, Object[] params) {
        try (Connection connection = borrow();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, params);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw fail("executeCommand", sql, e);
        }
    }

    @Override
    public int[] executeCommand(String sql, Collection<Object[]> paramsCollection) {
        if (paramsCollection == null || paramsCollection.isEmpty()) {
            return new int[0];
        }
        try (Connection connection = borrow();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            for (Object[] params : paramsCollection) {
                bind(statement, params);
                statement.addBatch();
            }
            return statement.executeBatch();
        } catch (SQLException e) {
            throw fail("executeCommand(batch)", sql, e);
        }
    }

    @Override
    public int executeQuery(String sql) {
        return executeQuery(sql, (Object[]) null, null);
    }

    @Override
    public int executeQuery(String sql, RowVisitor rowVisitor) {
        return executeQuery(sql, null, rowVisitor);
    }

    @Override
    public int executeQuery(String sql, Object[] params, RowVisitor rowVisitor) {
        try (Connection connection = borrow();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, params);
            try (ResultSet rs = statement.executeQuery()) {
                int rows = 0;
                while (rs.next()) {
                    if (rowVisitor != null) {
                        rowVisitor.visitRow(rs);
                    }
                    rows++;
                }
                return rows;
            }
        } catch (SQLException e) {
            throw fail("executeQuery", sql, e);
        }
    }

    @Override
    public <T> T executeQueryObject(String sql, ResultSetConvertor<T> convertor) {
        return executeQueryObject(sql, null, convertor);
    }

    @Override
    public <T> T executeQueryObject(String sql, Object[] params, ResultSetConvertor<T> convertor) {
        try (Connection connection = borrow();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, params);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? convertor.convert(rs) : null;
            }
        } catch (SQLException e) {
            throw fail("executeQueryObject", sql, e);
        }
    }

    @Override
    public <T> ArrayList<T> executeQueryObjectList(String sql, ResultSetConvertor<T> convertor) {
        return executeQueryObjectList(sql, null, convertor);
    }

    @Override
    public <T> ArrayList<T> executeQueryObjectList(String sql, Object[] params, ResultSetConvertor<T> convertor) {
        try (Connection connection = borrow();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, params);
            try (ResultSet rs = statement.executeQuery()) {
                ArrayList<T> result = ResultSetConvertor.newList();
                while (rs.next()) {
                    result.add(convertor.convert(rs));
                }
                return result;
            }
        } catch (SQLException e) {
            throw fail("executeQueryObjectList", sql, e);
        }
    }

    @Override
    public Db getMasterDbCommands() {
        return this;
    }

    /**
     * 借一个连接并把库名切到本逻辑库。
     *
     * <p><b>为什么在这里 {@code setCatalog}</b>：池是多个逻辑库共用的（同一个物理库 + 同一份
     * 池参数），库名不能写进池配置。失败时先归还连接再抛 —— 否则这条连接会带着未知的
     * catalog 留在池里。
     *
     * <p><b>为什么先比一次 {@code getCatalog()}（2026-12-02 加）</b>：云数据库代理
     * （RDS / PolarDB / Aurora Proxy）对每次 {@code setCatalog} 可能多一次往返、甚至把会话
     * 钉在某个后端节点上。池里的连接常常已经停在目标库（上一个借它的调用方切好了），
     * 这时再下发一次纯属浪费。相等就跳过。
     *
     * <p><b>{@code getCatalog()} 自己失败时照旧下发</b>：个别代理不支持读 catalog，
     * 那种情况下读不到不等于「已经切好了」；若因为省一次往返而让查询失败，代价远大于收益。
     */
    private Connection borrow() throws SQLException {
        Connection connection = dataSource.getConnection();
        if (catalog == null || catalog.isEmpty()) {
            return connection;
        }
        try {
            if (!catalog.equals(currentCatalogQuietly(connection))) {
                connection.setCatalog(catalog);
            }
        } catch (SQLException e) {
            try {
                connection.close();
            } catch (SQLException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
        return connection;
    }

    /**
     * 读当前库名；读不到（代理不支持 / 驱动抛错）时返回 {@code null}，让调用方照旧下发。
     *
     * <p>只吞这一条 {@code getCatalog} 的失败：它是优化判据，不是正确性判据 ——
     * 真正的 {@code setCatalog} 失败会照常抛出。
     */
    private static String currentCatalogQuietly(Connection connection) {
        try {
            return connection.getCatalog();
        } catch (SQLException e) {
            return null;
        }
    }

    private static void bind(PreparedStatement statement, Object[] params) throws SQLException {
        if (params == null) {
            return;
        }
        for (int i = 0; i < params.length; i++) {
            statement.setObject(i + 1, params[i]);
        }
    }

    private IllegalStateException fail(String operation, String sql, SQLException e) {
        // 不带参数值：那里可能有玩家数据/口令
        return new IllegalStateException("<JdbcDb> " + operation + " 失败：db=" + name + " sql=" + sql, e);
    }

    @Override
    public String toString() {
        return "JdbcDb[" + name + ']';
    }
}
