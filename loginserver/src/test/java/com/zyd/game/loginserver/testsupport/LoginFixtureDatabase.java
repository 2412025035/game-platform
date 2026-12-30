package com.zyd.game.loginserver.testsupport;

import com.zyd.game.jdbc.DriverManagerDataSource;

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

/**
 * 登录网关夹具库（{@code platform_test_login}）的准备入口：
 * 建库 → 执行 {@code 99-platform_test_login.fixture.sql}。
 *
 * <p>与 {@code LoginMultiEnvRealDbAndRedisE2ETest} 共用同一份夹具脚本，避免各测试类自己复制
 * 建库/解析逻辑造成漂移。只创建和写入 {@code platform_test_login}，不触碰部署方的 {@code resource}。
 */
public final class LoginFixtureDatabase {

    public static final String DB_PROPERTY = "platform.db.properties";
    public static final String FIXTURE_DATABASE = "platform_test_login";
    private static final String FIXTURE_SCRIPT = "99-platform_test_login.fixture.sql";

    private LoginFixtureDatabase() {
    }

    public record ConnectionInfo(String baseUrl, String fixtureUrl, String user, String password) {
    }

    /** 读 Surefire 注入的 {@code -Dplatform.db.properties}；缺配置/文件不存在直接失败。 */
    public static ConnectionInfo loadFromSystemProperties() {
        String path = System.getProperty(DB_PROPERTY);
        if (path == null || path.isBlank()) {
            throw new IllegalStateException("未提供 -D" + DB_PROPERTY + "，真实库用例不再跳过；"
                    + "默认请通过 mvn test 运行（Surefire 会注入本机开发配置）");
        }
        if (!Files.isRegularFile(Path.of(path))) {
            throw new IllegalStateException("properties 文件不存在：" + path);
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            props.load(in);
        } catch (IOException e) {
            throw new IllegalStateException("读取 " + path + " 失败", e);
        }
        String driver = props.getProperty("driver", "org.mariadb.jdbc.Driver");
        if (driver == null || driver.isBlank()) {
            driver = "org.mariadb.jdbc.Driver";
        }
        try {
            Class.forName(driver);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("JDBC 驱动不在 classpath：" + driver, e);
        }
        String baseUrl = props.getProperty("url");
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalStateException("properties 缺少 url：" + path);
        }
        String user = props.getProperty("user");
        String password = props.getProperty("password", "");
        return new ConnectionInfo(baseUrl, withDatabase(baseUrl, FIXTURE_DATABASE), user, password);
    }

    /** 幂等执行建库与夹具脚本；脚本里的建表语句不切库，必须在夹具库连接上执行。 */
    public static void prepare(ConnectionInfo info) {
        List<String> statements = readFixtureStatements();
        execute(info.baseUrl(), info.user(), info.password(),
                statements.stream().filter(LoginFixtureDatabase::isCreateDatabase).toList());
        execute(info.fixtureUrl(), info.user(), info.password(),
                statements.stream().filter(sql -> !isCreateDatabase(sql)).toList());
    }

    private static void execute(String url, String user, String password, List<String> statements) {
        try (Connection connection = new DriverManagerDataSource(url, user, password).getConnection();
             Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("夹具库准备失败（需要 CREATE DATABASE / CREATE / INSERT 权限）：url=" + url, e);
        }
    }

    private static List<String> readFixtureStatements() {
        Path script = fixtureScript();
        String raw;
        try {
            raw = Files.readString(script, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读不了夹具脚本：" + script, e);
        }
        List<String> statements = new ArrayList<>();
        for (String piece : raw.split(";")) {
            String sql = stripComments(piece);
            if (!sql.isEmpty()) {
                statements.add(sql);
            }
        }
        return statements;
    }

    private static Path fixtureScript() {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> candidates = List.of(
                cwd.resolve("db").resolve("test-fixtures").resolve(FIXTURE_SCRIPT),
                cwd.resolve("..").resolve("db").resolve("test-fixtures").resolve(FIXTURE_SCRIPT));
        for (Path candidate : candidates) {
            Path normalized = candidate.normalize();
            if (Files.isRegularFile(normalized)) {
                return normalized;
            }
        }
        throw new IllegalStateException("找不到夹具脚本 " + FIXTURE_SCRIPT + "，试过：" + candidates);
    }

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

    private static boolean isCreateDatabase(String sql) {
        return sql.trim().toUpperCase(java.util.Locale.ROOT).startsWith("CREATE DATABASE");
    }

    private static String withDatabase(String url, String database) {
        int slash = url.lastIndexOf('/');
        int query = url.indexOf('?', slash);
        String suffix = query < 0 ? "" : url.substring(query);
        return url.substring(0, slash + 1) + database + suffix;
    }
}
