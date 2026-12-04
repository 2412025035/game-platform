package com.zyd.game.gameserver.ops.ddl;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * {@link DdlDatabaseScanner} 的生产实现：{@code SHOW DATABASES}。
 *
 * <h2>为什么是 {@code SHOW DATABASES} 而不是查 {@code information_schema.SCHEMATA}</h2>
 * 前者只列<b>当前账号有权限看到</b>的库，与后续执行 DDL 的权限一致 ——
 * 用一个没有权限的库去执行只会得到 {@code Access denied}，提前列出来反而制造噪音。
 *
 * <p><b>并发</b>：无状态（只持连接工厂），可共享。
 */
public final class JdbcDatabaseScanner implements DdlDatabaseScanner {

    private final JdbcConnectionFactory connectionFactory;

    public JdbcDatabaseScanner(JdbcConnectionFactory connectionFactory) {
        this.connectionFactory = Objects.requireNonNull(connectionFactory, "connectionFactory");
    }

    @Override
    public List<String> listDatabases(DdlInstance instance) throws SQLException {
        List<String> databases = new ArrayList<String>();
        try (Connection connection = connectionFactory.open(instance);
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("SHOW DATABASES")) {
            while (resultSet.next()) {
                databases.add(resultSet.getString(1));
            }
        }
        return databases;
    }
}
