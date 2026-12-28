package com.zyd.game.gm;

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

import org.yaml.snakeyaml.Yaml;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

/**
 * GM 外部数据库测试的统一入口与隔离夹具。
 *
 * <h2>连接配置（默认连接真实数据库）</h2>
 * <ol>
 *   <li>显式属性：{@code -Dgm.db.properties=<仓库外 properties>} 或
 *       {@code -Dplatform.db.properties=<仓库外 properties>}；</li>
 *   <li>显式 YAML：{@code -Dplatform.db.config=<application.yml>}；</li>
 *   <li>默认：读取约定本地配置 {@code gm/gm-db.properties}（优先）或
 *       {@code gm/src/main/resources/application.yml}。</li>
 * </ol>
 * 约定配置缺失、驱动缺失或连接失败都直接失败（不再静默跳过）。
 *
 * <h2>隔离</h2>
 * 所有写入型用例必须传自己的测试库名（{@code platform_test_gm_*}），本类负责建库并执行
 * {@code db/schema/13-platform_gm.schema.sql}（或调用方指定的脚本）；不会使用配置里的
 * 原始库名（例如 {@code platform_gm}）执行写操作。
 */
public final class GmTestDatabase {

    /** 显式集成入口开关（由 POM 的 real-db-tests profile 设置；默认连接真库不再依赖它）。 */
    public static final String ENABLED_PROPERTY = "platform.integration.tests";

    private static final String PROPERTY_GM = "gm.db.properties";
    private static final String PROPERTY_PLATFORM = "platform.db.properties";
    private static final String PROPERTY_CONFIG = "platform.db.config";

    private static final String GM_SCHEMA_SCRIPT = "13-platform_gm.schema.sql";

    private static final List<String> CONFIG_JDBC_PREFIXES = List.of(
            "gm.audit.jdbc", "gm.params.jdbc", "gm.config-tables.jdbc", "gm.mail.jdbc");

    private GmTestDatabase() {
    }

    /** 已解析的连接信息；不打印到日志或断言消息（避免口令泄漏）。 */
    public record ConnectionConfig(String url, String user, String password, String driver, String source) {

        /** 指向指定测试库的新配置，driver 保持原值。 */
        public ConnectionConfig withDatabase(String database) {
            return new ConnectionConfig(GmTestDatabase.withDatabase(url, database), user, password, driver, source);
        }

        /** 供需要自己建池的用例使用（url 已切到测试库）。 */
        public Properties propertiesFor(String database) {
            Properties props = new Properties();
            props.setProperty("url", GmTestDatabase.withDatabase(url, database));
            props.setProperty("user", user == null ? "" : user);
            props.setProperty("password", password == null ? "" : password);
            props.setProperty("driver", driver == null ? "" : driver);
            return props;
        }
    }

    /** 解析连接配置；没有显式属性且未启用集成入口时跳过当前测试类。 */
    public static ConnectionConfig connection() {
        String gmPath = System.getProperty(PROPERTY_GM);
        if (nonBlank(gmPath)) {
            return fromProperties(PROPERTY_GM, Path.of(gmPath));
        }
        String platformPath = System.getProperty(PROPERTY_PLATFORM);
        if (nonBlank(platformPath)) {
            return fromProperties(PROPERTY_PLATFORM, Path.of(platformPath));
        }
        String configPath = System.getProperty(PROPERTY_CONFIG);
        if (nonBlank(configPath)) {
            return fromYaml(PROPERTY_CONFIG, Path.of(configPath));
        }
        Path localProperties = firstExisting(
                Path.of("gm/gm-db.properties"),
                Path.of("gm-db.properties"),
                Path.of("../gm/gm-db.properties"),
                Path.of("../gm-db.properties"));
        if (localProperties != null) {
            return fromProperties("约定本地配置 " + localProperties, localProperties);
        }
        Path localYaml = firstExisting(
                Path.of("gm/src/main/resources/application.yml"),
                Path.of("src/main/resources/application.yml"),
                Path.of("../gm/src/main/resources/application.yml"));
        if (localYaml != null) {
            return fromYaml("约定本地配置 " + localYaml, localYaml);
        }
        throw new IllegalStateException("找不到本地数据库配置：未提供 -D" + PROPERTY_GM + " / -D"
                + PROPERTY_PLATFORM + " / -D" + PROPERTY_CONFIG + "，且未找到 gm/gm-db.properties 或 application.yml");
    }

    /** 打开隔离的 GM 测试库并执行 GM schema。 */
    public static Jdbc open(String fixtureDatabase) {
        return open(fixtureDatabase, GM_SCHEMA_SCRIPT);
    }

    /** 打开隔离的测试库并执行指定 schema 脚本（脚本位于 {@code db/schema/}）。 */
    public static Jdbc open(String fixtureDatabase, String schemaScriptName) {
        ConnectionConfig config = connection();
        ensureFixtureSchema(config, fixtureDatabase, schemaScriptName);
        return new Jdbc(new DriverManagerDataSource(config.withDatabase(fixtureDatabase).url(),
                config.user(), config.password()));
    }

    /** 建库并执行 schema；脚本中的 {@code USE} 被跳过，目标库由连接显式切换。 */
    private static void ensureFixtureSchema(ConnectionConfig config, String fixtureDatabase,
                                            String schemaScriptName) {
        String script;
        try {
            script = Files.readString(schemaScript(schemaScriptName), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读不了建表脚本：" + schemaScriptName, e);
        }
        DataSource admin = new DriverManagerDataSource(withDatabase(config.url(), ""),
                config.user(), config.password());
        try (Connection connection = admin.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS `" + fixtureDatabase
                    + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
            statement.execute("USE `" + fixtureDatabase + "`");
            for (String sql : splitStatements(script)) {
                if (sql.toUpperCase(java.util.Locale.ROOT).startsWith("USE ")) {
                    continue;
                }
                statement.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("建夹具库失败（source=" + config.source()
                    + "，target=" + fixtureDatabase + "）", e);
        }
    }

    private static ConnectionConfig fromProperties(String source, Path path) {
        if (!Files.isRegularFile(path)) {
            throw new IllegalStateException("properties 文件不存在（source=" + source + "）");
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(path)) {
            props.load(in);
        } catch (IOException e) {
            throw new IllegalStateException("读不了 properties（source=" + source + "）："
                    + e.getClass().getSimpleName(), e);
        }
        String url = props.getProperty("url");
        if (!nonBlank(url)) {
            throw new IllegalStateException("properties 缺少 url（source=" + source + "）");
        }
        String driver = nonBlank(props.getProperty("driver"))
                ? props.getProperty("driver").trim()
                : "org.mariadb.jdbc.Driver";
        ensureDriver(driver, source);
        String normalized = normalizeUrl(url);
        return new ConnectionConfig(normalized, props.getProperty("user", ""),
                props.getProperty("password", ""), driver, source);
    }

    private static ConnectionConfig fromYaml(String source, Path path) {
        if (!Files.isRegularFile(path)) {
            throw new IllegalStateException("YAML 配置文件不存在（source=" + source + "）");
        }
        String text;
        try {
            text = Files.readString(path, StandardCharsets.UTF_8)
                    .replaceAll("(?m)^(\\s*(?:-\\s+)?[^:#\\s][^:#]*:\\s*)(@[^@\\s]*@)\\s*$", "$1'$2'");
        } catch (IOException e) {
            throw new IllegalStateException("读不了 YAML（source=" + source + "）："
                    + e.getClass().getSimpleName(), e);
        }
        Object root = new Yaml().load(text);
        for (String prefix : CONFIG_JDBC_PREFIXES) {
            Object node = root;
            for (String key : prefix.split("\\.")) {
                node = node instanceof java.util.Map<?, ?> map ? map.get(key) : null;
            }
            if (!(node instanceof java.util.Map<?, ?> map)) {
                continue;
            }
            String url = resolvePlaceholder(stringOf(map.get("url")));
            if (!nonBlank(url)) {
                continue;
            }
            String user = resolvePlaceholder(stringOf(map.get("username")));
            String password = resolvePlaceholder(stringOf(map.get("password")));
            String driver = nonBlank(resolvePlaceholder(stringOf(map.get("driver"))))
                    ? resolvePlaceholder(stringOf(map.get("driver"))).trim()
                    : "org.mariadb.jdbc.Driver";
            ensureDriver(driver, source);
            return new ConnectionConfig(normalizeUrl(url.trim()), nullToEmpty(user), nullToEmpty(password),
                    driver, source);
        }
        throw new IllegalStateException("YAML 配置文件里没有可用的 JDBC 连接块（source=" + source + "）");
    }

    private static void ensureDriver(String driver, String source) {
        try {
            Class.forName(driver);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("JDBC 驱动不在 classpath（driver=" + driver + "，source=" + source + "）", e);
        }
    }

    private static String normalizeUrl(String url) {
        if (url.startsWith("jdbc:mysql:") && !url.contains("permitMysqlScheme")) {
            return url + (url.contains("?") ? "&" : "?") + "permitMysqlScheme=true";
        }
        return url;
    }

    private static String resolvePlaceholder(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        if (!text.startsWith("${") || !text.endsWith("}")) {
            return text;
        }
        String body = text.substring(2, text.length() - 1);
        int colon = body.indexOf(':');
        String name = colon < 0 ? body : body.substring(0, colon);
        String fallback = colon < 0 ? "" : body.substring(colon + 1);
        String value = System.getenv(name);
        return value != null && !value.isBlank() ? value : fallback;
    }

    private static String stringOf(Object value) {
        return value instanceof String text ? text : null;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static Path firstExisting(Path... candidates) {
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate.toAbsolutePath().normalize())) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        return null;
    }

    private static Path schemaScript(String schemaScriptName) {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> candidates = List.of(
                cwd.resolve("db").resolve("schema").resolve(schemaScriptName),
                cwd.resolve("..").resolve("db").resolve("schema").resolve(schemaScriptName),
                cwd.resolve("..").resolve("..").resolve("db").resolve("schema").resolve(schemaScriptName));
        for (Path candidate : candidates) {
            Path normalized = candidate.normalize();
            if (Files.isRegularFile(normalized)) {
                return normalized;
            }
        }
        throw new IllegalStateException("找不到建表脚本 " + schemaScriptName + "，试过：" + candidates);
    }

    /** 把 JDBC URL 的库名换成目标库；保留主机、端口与查询参数。 */
    public static String withDatabase(String url, String database) {
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("properties 里没有 url");
        }
        int query = url.indexOf('?');
        String base = query < 0 ? url : url.substring(0, query);
        String suffix = query < 0 ? "" : url.substring(query);
        int scheme = base.indexOf("//");
        int slash = base.indexOf('/', scheme < 0 ? 0 : scheme + 2);
        return (slash < 0 ? base + "/" : base.substring(0, slash + 1)) + database + suffix;
    }

    /**
     * 按分号切 SQL 语句：跳过 {@code --} 行注释与字符串字面量中的分号。
     * 建表脚本的 COMMENT 里包含分号（如 {@code type:defineId:amount;...}），不能用 {@code split(";")}。
     */
    static List<String> splitStatements(String text) {
        StringBuilder cleaned = new StringBuilder();
        for (String line : text.split("\\R")) {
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
