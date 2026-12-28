package com.zyd.game.misc;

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
 * <b>真实库用例的夹具</b>：读仓库外的 JDBC properties、建一个测试库、执行
 * {@code game-platform/db/schema/11-platform_config.schema.sql}，返回指向该库的 {@link Jdbc}。
 *
 * <p><b>为什么抽出来</b>：{@code platform_config} 库的两组用例（玩法配置、运营参数）都要
 * 同一套动作。两处各抄一份的代价不是重复本身，而是<b>建库脚本的读取方式会漂移</b> ——
 * 一处按 {@code game-platform/} 找脚本、另一处按 {@code game-platform/misc/} 找，结果是一边跑、一边被
 * {@link Assume} 静默跳过，而跳过在报告里看起来和「通过」差不多。
 *
 * <p><b>为什么用真实建表脚本而不是另写一份测试样例</b>：这两张表是 <b>game-platform 自己的</b>，
 * 脚本是唯一的结构来源。脚本加一列而用例没跟上时，真库用例会立刻红；另写一份样例则会出现
 * 「样例是新的、线上脚本是旧的」这种最难查的漂移。脚本里的 {@code USE platform_config}
 * 会被跳过，改由连接自身的库（测试库）决定目标 —— <b>用例不会碰生产库</b>。
 *
 * <p><b>缺省跳过</b>：本模块不声明 JDBC 驱动（MySQL Connector/J 是 GPL-2.0，与本工程许可不兼容），
 * 驱动由部署方通过 {@code -Preal-db-tests} 放进测试作用域。没有
 * {@code -Dplatform.db.properties} 时用 {@link Assume} 跳过，否则没装库的机器上
 * {@code mvn install} 会红。
 *
 * <p><b>并发</b>：静态方法，无共享状态。多个用例类各自建自己的测试库，互不干扰。
 */
public final class PlatformConfigFixture {

    /** 仓库外的 JDBC properties（见 {@code docs/reference/database-schema.md} §5.2）。 */
    public static final String PROPERTY = "platform.db.properties";

    /** 建表脚本：与 {@code game-platform/db/schema/} 下的文件保持一致（这是唯一的结构来源）。 */
    public static final String SCHEMA_SCRIPT = "11-platform_config.schema.sql";

    private PlatformConfigFixture() {
    }

    /**
     * 建好（幂等）测试库并返回指向它的数据层。
     *
     * @param fixtureDatabase 测试库名，例如 {@code platform_test_configparam}；
     *                        与生产库分开，用例只在自己建的库里增删行
     * @return 指向测试库的 {@link Jdbc}
     */
    public static Jdbc open(String fixtureDatabase) {
        Properties properties = loadProperties();
        String url = properties.getProperty("url");
        String user = properties.getProperty("user");
        String password = properties.getProperty("password");
        ensureFixtureSchema(new DriverManagerDataSource(url, user, password), fixtureDatabase);
        return new Jdbc(new DriverManagerDataSource(withDatabase(url, fixtureDatabase), user, password));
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

    /** 把 JDBC URL 里的库名换掉（{@code jdbc:mysql://host:port/db?params} → 换成测试库）。 */
    private static String withDatabase(String url, String database) {
        if (url == null || url.isEmpty()) {
            throw new IllegalStateException("<" + PlatformConfigFixture.class.getSimpleName() + "> properties 里没有 url");
        }
        int slash = url.lastIndexOf('/');
        int query = url.indexOf('?', slash);
        String suffix = query < 0 ? "" : url.substring(query);
        return url.substring(0, slash + 1) + database + suffix;
    }

    /**
     * 建测试库并执行建表脚本，幂等。
     *
     * <p>脚本里的 {@code USE} 一律跳过，改由连接自身的库决定目标 —— 这样脚本可以继续给
     * 运维直接执行，用例也不必维护第二份 DDL。
     */
    private static void ensureFixtureSchema(DataSource base, String fixtureDatabase) {
        String script;
        try {
            script = Files.readString(schemaScript(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读不了建表脚本：" + schemaScript(), e);
        }
        try (Connection connection = base.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS `" + fixtureDatabase
                    + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
            statement.execute("USE `" + fixtureDatabase + "`");
            for (String raw : script.split(";")) {
                String trimmed = stripComments(raw);
                if (trimmed.isEmpty() || trimmed.toUpperCase(java.util.Locale.ROOT).startsWith("USE ")) {
                    continue;
                }
                statement.execute(trimmed);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("建夹具库失败（检查 properties 指向的账号是否有 CREATE 权限）", e);
        }
    }

    /**
     * 建表脚本的路径：用例既可能从 {@code game-platform/} 跑（IDE、手工 java），
     * 也可能从 {@code game-platform/misc/} 跑（Maven 模块目录），两种都要能找到 ——
     * 只认一种的结果是另一种下整类被静默跳过，而那种现象看起来像「全绿」。
     */
    private static Path schemaScript() {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> candidates = new ArrayList<Path>();
        candidates.add(cwd.resolve("db").resolve("schema").resolve(SCHEMA_SCRIPT));
        candidates.add(cwd.resolve("..").resolve("db").resolve("schema").resolve(SCHEMA_SCRIPT));
        candidates.add(cwd.resolve("misc").resolve("..").resolve("db").resolve("schema").resolve(SCHEMA_SCRIPT));
        for (Path candidate : candidates) {
            Path normalized = candidate.normalize();
            if (Files.isRegularFile(normalized)) {
                return normalized;
            }
        }
        throw new IllegalStateException("找不到建表脚本 " + SCHEMA_SCRIPT + "，试过：" + candidates);
    }

    /** 去掉行注释与空行：脚本是给人读的，直接用 JDBC 执行要先把注释剥掉。 */
    private static String stripComments(String raw) {
        StringBuilder builder = new StringBuilder();
        for (String line : raw.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                continue;
            }
            builder.append(line).append('\n');
        }
        return builder.toString().trim();
    }
}
