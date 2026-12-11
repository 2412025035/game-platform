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
import java.util.Properties;

import javax.sql.DataSource;

import org.junit.Assume;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

/**
 * 真实库用例的共用前置：读仓库外的 {@code -Dplatform.db.properties}、建测试库、
 * 执行 {@code game-platform/db/schema/20-user_z.schema.sql}。
 *
 * <h2>为什么缺省跳过</h2>
 * 本模块不声明 JDBC 驱动（GPL-2.0 的 MySQL Connector/J 与许可不兼容），
 * 用 {@code -Dplatform.db.properties=<仓库外的 properties>} 显式开启；缺省 {@link Assume} 跳过。
 *
 * <p><b>为什么是 public</b>：物品相关的真库用例分布在多个包
 * （{@code ...user.item} 与 {@code ...user.mail}），复制一份会让「建库脚本读哪个文件」
 * 在几处各自漂移，而漂移的表现是「一边全绿、另一边静默跳过」。
 */
public final class ItemStoreTestDatabase {

    /** 指向 {@code url / user / password / driver} 的 properties 文件（仓库外）。 */
    static final String PROPERTY = "platform.db.properties";

    /** 建表脚本（唯一的结构来源：玩家分片库，含物品三张表 + user_mail）。 */
    static final String SCHEMA_SCRIPT = "20-user_z.schema.sql";

    private ItemStoreTestDatabase() {
    }

    /**
     * 打开测试库。
     *
     * @param fixtureDatabase 测试库名（与生产库分开，例如 {@code platform_test_item}）
     */
    public static Jdbc open(String fixtureDatabase) {
        Properties properties = loadProperties();
        String url = properties.getProperty("url");
        String user = properties.getProperty("user");
        String password = properties.getProperty("password");
        ensureFixtureSchema(new DriverManagerDataSource(url, user, password), fixtureDatabase);
        return new Jdbc(new DriverManagerDataSource(withDatabase(url, fixtureDatabase), user, password));
    }

    /** 读 {@code platform.db.properties}（已做跳过判断）。 */
    static Properties properties() {
        return loadProperties();
    }

    /** 把 properties 里的 URL 换成测试库（给需要自己建连接池的用例用）。 */
    static String fixtureUrl(Properties properties, String fixtureDatabase) {
        return withDatabase(properties.getProperty("url"), fixtureDatabase);
    }

    private static Properties loadProperties() {
        String path = System.getProperty(PROPERTY);
        Assume.assumeTrue("未提供 -D" + PROPERTY + "，跳过真实库用例", path != null && !path.isBlank());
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

    /** 把 JDBC URL 里的库名换掉（{@code jdbc:mysql://host:port/db?params} → 换成测试库）。 */
    private static String withDatabase(String url, String database) {
        if (url == null || url.isEmpty()) {
            throw new IllegalStateException("<ItemStoreTestDatabase> properties 里没有 url");
        }
        int slash = url.lastIndexOf('/');
        int query = url.indexOf('?', slash);
        String suffix = query < 0 ? "" : url.substring(query);
        return url.substring(0, slash + 1) + database + suffix;
    }

    /** 建测试库并执行建表脚本（{@code USE} 一律跳过，改由连接自身切换），幂等。 */
    private static void ensureFixtureSchema(DataSource dataSource, String fixtureDatabase) {
        // 用共享的切分器：它会跳过注释行，且**不切字符串字面量里的分号** ——
        // 建表脚本的 COMMENT 里就有分号（例如 user_mail.Attachments 的「type:defineId:amount;…」），
        // 朴素的 split(";") 会把一条 CREATE 切成两半，报「SQL 语法错误」而看不出原因。
        List<String> statements = new ArrayList<>();
        for (String statement : ItemShardTestSupport.splitStatements(readSchemaScript())) {
            String trimmed = statement.trim();
            if (trimmed.isEmpty() || trimmed.toUpperCase(java.util.Locale.ROOT).startsWith("USE ")) {
                continue;
            }
            statements.add(trimmed);
        }
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS `" + fixtureDatabase
                    + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
            // 必须先切库：脚本里的 USE 被跳过了，否则表会建到 properties 里那个库上，
            // 而症状是「建库成功了、测试全红：表不存在」。
            statement.execute("USE `" + fixtureDatabase + "`");
            for (String sql : statements) {
                statement.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("建夹具库失败（检查 properties 指向的账号是否有 CREATE 权限）", e);
        }
    }

    private static String readSchemaScript() {
        try {
            return Files.readString(schemaScript(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读不了建表脚本：" + schemaScript(), e);
        }
    }

    /**
     * 建表脚本的路径：用例既可能从 {@code game-platform/} 跑（IDE、手工 java），
     * 也可能从 {@code game-platform/mainserver/} 跑（Maven 模块目录），两种都要能找到 ——
     * 只认一种的结果是另一种下整类被静默跳过，而那种现象看起来像「全绿」。
     */
    private static Path schemaScript() {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> candidates = new ArrayList<>();
        candidates.add(cwd.resolve("db").resolve("schema").resolve(SCHEMA_SCRIPT));
        candidates.add(cwd.resolve("..").resolve("db").resolve("schema").resolve(SCHEMA_SCRIPT));
        candidates.add(cwd.resolve("mainserver").resolve("..").resolve("db").resolve("schema").resolve(SCHEMA_SCRIPT));
        for (Path candidate : candidates) {
            Path normalized = candidate.normalize();
            if (Files.isRegularFile(normalized)) {
                return normalized;
            }
        }
        throw new IllegalStateException("找不到建表脚本 " + SCHEMA_SCRIPT + "，试过：" + candidates);
    }
}
