package com.zyd.game.misc.observation.permit;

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

import org.junit.Assume;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

/**
 * 扩容记录真实库用例的共用前置：读仓库外的 {@code -Dplatform.db.properties}、建
 * {@code platform_test_permit}、执行 {@code db/schema/13-platform_gm.schema.sql}。
 *
 * <h2>夹具库与生产库分开</h2>
 * 只建 {@code platform_test_permit}，不碰 {@code platform_gm}。脚本里的其它两张 GM 表
 * （{@code gm_audit_log} / {@code gm_item_command} / {@code user_mail_outbox}）也会被一起建出来 ——
 * 这是刻意的：它们与 {@code actor_permit_expansion_log} 在同一个脚本里，
 * 只执行其中一段就等于验证了一个「不存在于真实建库路径上」的结构。
 *
 * <h2>为什么缺省跳过</h2>
 * {@code misc} 不声明 MySQL 驱动（许可不兼容），驱动只在 {@code real-db-tests} profile 下进入测试作用域；
 * 没有 {@code -Dplatform.db.properties} 时 {@link Assume} 跳过，而不是失败。
 *
 * <h2>与 {@code MailTestDatabase} 的关系</h2>
 * 两个类各自持有一份「建库 + 切库 + 按分号切语句」的实现。刻意不共享：
 * 它们读的是**不同的建表脚本**（20-user_z 与 13-platform_gm），
 * 抽成公共工具后一旦有人为了邮件用例改脚本名，这批用例会静默连到另一个库 ——
 * 而那种失败看起来像「表不存在」。
 */
final class PermitExpansionTestDatabase {

    /** 指向 {@code url / user / password / driver} 的 properties 文件（仓库外）。 */
    static final String PROPERTY = "platform.db.properties";

    /** 建表脚本（唯一的结构来源：GM 运营库）。 */
    static final String SCHEMA_SCRIPT = "13-platform_gm.schema.sql";

    /** 夹具库名。固定而不随机：用例之间互相看不见彼此的数据靠 {@code DELETE}，不靠换库。 */
    static final String FIXTURE_DATABASE = "platform_test_permit";

    private PermitExpansionTestDatabase() {
    }

    /**
     * 打开夹具库（不存在则创建，表结构按建表脚本幂等执行）。
     *
     * @return 已指向 {@code platform_test_permit} 的 JDBC 封装
     */
    static Jdbc open() {
        Properties properties = loadProperties();
        ensureFixtureSchema(new DriverManagerDataSource(
                properties.getProperty("url"),
                properties.getProperty("user"),
                properties.getProperty("password")));
        return new Jdbc(new DriverManagerDataSource(
                withDatabase(properties.getProperty("url"), FIXTURE_DATABASE),
                properties.getProperty("user"),
                properties.getProperty("password")));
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

    private static void ensureFixtureSchema(DriverManagerDataSource admin) {
        String sqlText = readSchemaScript();
        try (Connection connection = admin.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS `" + FIXTURE_DATABASE
                    + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
            // 必须先切库：脚本里的语句不带库名，不切会建到 properties 指向的那个库上，
            // 而症状是「建库成功、用例全红：表不存在」。
            statement.execute("USE `" + FIXTURE_DATABASE + "`");
            for (String sql : splitStatements(sqlText)) {
                if (sql.toUpperCase(java.util.Locale.ROOT).startsWith("USE ")) {
                    continue;
                }
                statement.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("建夹具库失败（检查 properties 指向的账号是否有 CREATE 权限）："
                    + FIXTURE_DATABASE, e);
        }
    }

    /**
     * 建表脚本的路径：既可能从 {@code game-platform/}（IDE / 手工 java）跑，
     * 也可能从 {@code game-platform/misc/}（Maven 模块目录）跑，两种都要能找到。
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

    /** 按分号切语句：跳过注释行，且不切字符串字面量里的分号。 */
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
