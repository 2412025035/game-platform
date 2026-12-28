package com.zyd.game.misc.mail;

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
 * 邮件真实库用例的共用前置：读仓库外的 {@code -Dplatform.db.properties}、
 * 建测试库、执行 {@code game-platform/db/schema/20-user_z.schema.sql}。
 *
 * <h2>为什么缺省跳过</h2>
 * 本模块不声明 JDBC 驱动（GPL-2.0 的 MySQL Connector/J 与许可不兼容），
 * 用 {@code -Dplatform.db.properties=<仓库外的 properties>} 显式开启；缺省 {@link Assume} 跳过。
 *
 * <p><b>为什么是 public</b>：邮件相关的真库用例分布在 {@code mail} 与 {@code mail.retention}
 * 两个包（后者是 2026-12-02 加的保留清理），复制一份会让「建库脚本读哪个文件」
 * 在几处各自漂移，而漂移的表现是「一边全绿、另一边静默跳过」。
 *
 * <p><b>夹具库与生产库分开</b>：{@code platform_test_*} 只给用例用，不参与建库、不随发行包交付。
 */
public final class MailTestDatabase {

    /** 指向 {@code url / user / password / driver} 的 properties 文件（仓库外）。 */
    static final String PROPERTY = "platform.db.properties";

    /** 建表脚本（唯一的结构来源：玩家分片库，含物品三张表 + user_mail）。 */
    static final String SCHEMA_SCRIPT = "20-user_z.schema.sql";

    private MailTestDatabase() {
    }

    /**
     * 打开测试库（不存在则创建，表结构按建表脚本幂等执行）。
     *
     * @param fixtureDatabase 测试库名（与生产库分开，例如 {@code platform_test_mail}）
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

    /**
     * 重新执行建表脚本（用例要验证「脚本本身」而不是「库里碰巧已有的表」时用）。
     *
     * <p>典型场景：验证新增索引确实写在脚本里 —— 若库里早就有这张表，
     * {@code CREATE TABLE IF NOT EXISTS} 不会补索引，用例会在旧库上假绿。
     */
    public static void recreateSchema(String fixtureDatabase) {
        Properties properties = loadProperties();
        ensureFixtureSchema(new DriverManagerDataSource(
                properties.getProperty("url"), properties.getProperty("user"),
                properties.getProperty("password")), fixtureDatabase);
    }

    /** 把 properties 里的 URL 换成测试库（给需要自己建连接池的用例用）。 */
    static String fixtureUrl(Properties properties, String fixtureDatabase) {
        return withDatabase(properties.getProperty("url"), fixtureDatabase);
    }

    private static Properties loadProperties() {
        String path = System.getProperty(PROPERTY);
        if (path == null || path.isBlank()) {
            throw new IllegalStateException("未提供 -D" + PROPERTY + "，真实库用例不再跳过；"
                    + "默认请通过 mvn test 运行（Surefire 会注入本机开发配置）");
        }
        if (!Files.isRegularFile(Path.of(path))) {
            throw new IllegalStateException("properties 文件不存在：" + path);
        }
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            properties.load(in);
        } catch (IOException e) {
            throw new IllegalStateException("读不了 properties：" + path, e);
        }
        String driver = properties.getProperty("driver", "org.mariadb.jdbc.Driver");
        if (driver == null || driver.isBlank()) {
            driver = "org.mariadb.jdbc.Driver";
        }
        try {
            Class.forName(driver);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("JDBC 驱动不在 classpath：" + driver, e);
        }
        return properties;
    }

    private static String withDatabase(String url, String database) {
        int query = url.indexOf('?');
        String base = query < 0 ? url : url.substring(0, query);
        String suffix = query < 0 ? "" : url.substring(query);
        int slash = base.lastIndexOf('/');
        if (slash < 0) {
            throw new IllegalStateException("URL 里找不到库名：" + url);
        }
        return base.substring(0, slash + 1) + database + suffix;
    }

    private static void ensureFixtureSchema(DataSource admin, String database) {
        String sqlText = readSchemaScript();
        try (Connection connection = admin.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS `" + database
                    + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
            // 必须先切库：脚本里的 USE 被跳过了，否则表会建到 properties 里那个库上，
            // 而症状是「建库成功了、测试全红：表不存在」。
            statement.execute("USE `" + database + "`");
            for (String sql : splitStatements(sqlText)) {
                if (sql.toUpperCase(java.util.Locale.ROOT).startsWith("USE ")) {
                    continue;
                }
                statement.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("建夹具库失败（检查 properties 指向的账号是否有 CREATE 权限）："
                    + database, e);
        }
    }

    /**
     * 建表脚本的路径：用例既可能从 {@code game-platform/} 跑（IDE、手工 java），
     * 也可能从 {@code game-platform/misc/} 跑（Maven 模块目录），两种都要能找到 ——
     * 只认一种的结果是另一种下整类被静默跳过，而那种现象看起来像「全绿」。
     */
    private static String readSchemaScript() {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> candidates = new ArrayList<>();
        candidates.add(cwd.resolve("db").resolve("schema").resolve(SCHEMA_SCRIPT));
        candidates.add(cwd.resolve("..").resolve("db").resolve("schema").resolve(SCHEMA_SCRIPT));
        for (Path candidate : candidates) {
            Path normalized = candidate.normalize();
            if (Files.isRegularFile(normalized)) {
                try {
                    return Files.readString(normalized, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new IllegalStateException("读不了建表脚本：" + normalized, e);
                }
            }
        }
        throw new IllegalStateException("找不到建表脚本 " + SCHEMA_SCRIPT + "，试过：" + candidates);
    }

    /**
     * 按分号切语句：跳过注释行，且不切字符串字面量里的分号。
     *
     * <p>建表脚本的 {@code COMMENT} 里有中文但没有分号；仍按引号状态切，是因为将来可能有人
     * 在注释里写分号，而那种错误会以「语法错误在某个奇怪的偏移」出现，很难定位。
     */
    private static List<String> splitStatements(String text) {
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
}
