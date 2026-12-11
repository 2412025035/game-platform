package com.zyd.game.gameserver.user.item;


import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import javax.sql.DataSource;

import org.junit.Assume;

import com.zyd.game.jdbc.SqlExecutor;
import com.zyd.game.misc.item.ItemType;

/**
 * 物品分片相关用例的共用夹具：真库连接、建库建表、按用户读余额。
 *
 * <p><b>为什么抽出来</b>：{@code ItemShardRoutingTest}（{@code Jdbc} 路由）与
 * {@code DbSqlExecutorTest}（{@code Db} 适配器）用的是<b>同一套</b>库与表结构，
 * 各写一份的结果是「哪天建表脚本改了，只改到一处」—— 那时另一个用例会对着旧结构跑，
 * 失败信息还指向业务代码。
 *
 * <p><b>缺省跳过</b>：没给 {@code -Dplatform.db.properties} 时用 {@link Assume} 跳过，
 * 否则没装库的机器上 {@code mvn install} 会红。
 */
public final class ItemShardTestSupport {

    static final String PROPERTY = "platform.db.properties";

    /** 建表脚本（相对模块目录，兼容从 game-platform/ 聚合目录执行）。 */
    private static final String SCHEMA_SCRIPT = "20-user_z.schema.sql";

    private ItemShardTestSupport() {
    }

    /** 读连接配置；缺配置/缺驱动时 {@link Assume} 跳过。 */
    public static Properties loadProperties() {
        String path = System.getProperty(PROPERTY);
        Assume.assumeTrue("未提供 -D" + PROPERTY + "，跳过真实库用例",
                path != null && !path.isBlank());
        Assume.assumeTrue("properties 文件不存在：" + path, Files.isRegularFile(Path.of(path)));
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            properties.load(in);
        } catch (IOException e) {
            Assume.assumeNoException("读不了 properties：" + path, e);
        }
        try {
            Class.forName(properties.getProperty("driver", "com.mysql.cj.jdbc.Driver"));
        } catch (ClassNotFoundException e) {
            Assume.assumeNoException("JDBC 驱动不在 classpath（本模块不声明驱动依赖）", e);
        }
        return properties;
    }

    /** 把 URL 的库名换掉（保留查询参数）。 */
    public static String withDatabase(String url, String database) {
        int query = url.indexOf('?');
        String base = query < 0 ? url : url.substring(0, query);
        String suffix = query < 0 ? "" : url.substring(query);
        int slash = base.lastIndexOf('/');
        if (slash < 0) {
            throw new IllegalStateException("URL 里找不到库名：" + url);
        }
        return base.substring(0, slash + 1) + database + suffix;
    }

    /** 建库并按 {@code db/schema/20-user_z.schema.sql} 建表（幂等）。 */
    public static void ensureSchema(DataSource admin, String database) {
        Path script = Path.of("db", "schema", SCHEMA_SCRIPT);
        if (!Files.isRegularFile(script)) {
            script = Path.of("..", "db", "schema", SCHEMA_SCRIPT);
        }
        String sqlText;
        try {
            sqlText = Files.readString(script, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读不了建表脚本：" + script, e);
        }
        try (Connection connection = admin.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS `" + database
                    + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
            statement.execute("USE `" + database + "`");
            for (String sql : splitStatements(sqlText)) {
                if (sql.toUpperCase(java.util.Locale.ROOT).startsWith("USE ")) {
                    continue;
                }
                statement.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("建测试库失败：" + database, e);
        }
    }

    /**
     * 按分号切语句，但跳过注释行且<b>不切字符串字面量里的分号</b>
     * （建表脚本的 COMMENT 里有中文，不含分号；这里防的是以后加进去）。
     */
    public static List<String> splitStatements(String text) {
        StringBuilder cleaned = new StringBuilder();
        for (String line : text.split("\r?\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("--") || trimmed.isEmpty()) {
                continue;
            }
            cleaned.append(line).append('\n');
        }
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (c == '\'') {
                if (inQuote && i + 1 < cleaned.length() && cleaned.charAt(i + 1) == '\'') {
                    current.append("''");
                    i++;
                    continue;
                }
                inQuote = !inQuote;
                current.append(c);
            } else if (c == ';' && !inQuote) {
                String statement = current.toString().trim();
                if (!statement.isEmpty()) {
                    statements.add(statement);
                }
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        String tail = current.toString().trim();
        if (!tail.isEmpty()) {
            statements.add(tail);
        }
        return statements;
    }

    /** 某个用户的余额（没有行返回 {@code null}）。 */
    public static Long amountOf(SqlExecutor executor, long userId) {
        List<Long> amounts = executor.query(
                "SELECT Amount FROM user_item WHERE UserId = ? AND ItemType = ?",
                rs -> rs.getLong("Amount"), userId, ItemType.CURRENCY.storageName());
        return amounts.isEmpty() ? null : amounts.get(0);
    }

    /** 某个用户在 {@code user_item} 里的行数（跨库查错库时用它断言）。 */
    public static int countOf(SqlExecutor executor, long userId) {
        return executor.query("SELECT UserId FROM user_item WHERE UserId = ?",
                rs -> rs.getLong("UserId"), userId).size();
    }
}
