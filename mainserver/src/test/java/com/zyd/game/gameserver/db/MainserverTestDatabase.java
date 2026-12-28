package com.zyd.game.gameserver.db;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * 主服数据库测试的默认配置与隔离库助手。
 *
 * <p>默认读取 {@code platform.db.properties}（Surefire 默认指向仓库内本机开发配置，
 * 找不到时再回退 {@code gm/gm-db.properties}）；配置缺失、驱动缺失、连库失败均直接失败。
 * 写入型用例通过 {@link #openIsolated(String)} 建自己的独立测试库，不写通用库。
 */
public final class MainserverTestDatabase {

    private MainserverTestDatabase() {
    }

    /** 已准备好的隔离测试库连接。 */
    public record TestDatabase(String url, String user, String password) {
    }

    /** 读取平台业务库连接配置（显式 {@code -D} 优先，其次约定本地配置）。 */
    public static Properties connectionProperties() {
        String path = System.getProperty("platform.db.properties");
        if (blank(path)) {
            path = System.getProperty("gm.db.properties");
        }
        if (blank(path)) {
            Path local = firstExisting(Path.of("gm/gm-db.properties"), Path.of("gm-db.properties"),
                    Path.of("../gm/gm-db.properties"), Path.of("../gm-db.properties"));
            if (local != null) {
                path = local.toString();
            }
        }
        if (blank(path)) {
            throw new IllegalStateException("找不到数据库配置：未提供 -Dplatform.db.properties，且未找到 gm/gm-db.properties");
        }
        Properties props = load(path, false);
        if (blank(props.getProperty("url"))) {
            throw new IllegalStateException("数据库配置缺少 url：" + path);
        }
        props.setProperty("url", normalizeUrl(props.getProperty("url")));
        return props;
    }

    /** 资源库测试配置：显式 {@code platform.resource.db.properties} 优先，否则用约定配置并换库名为 resource。 */
    public static Properties resourceProperties() {
        String path = System.getProperty("platform.resource.db.properties");
        if (!blank(path)) {
            Properties props = load(path, false);
            if (!blank(props.getProperty("url"))) {
                props.setProperty("url", normalizeUrl(props.getProperty("url")));
            }
            return props;
        }
        Properties props = connectionProperties();
        props.setProperty("url", withDatabase(props.getProperty("url"), "resource"));
        return props;
    }

    /** 创建隔离测试库并返回指向它的连接信息；建库失败直接抛出。 */
    public static TestDatabase openIsolated(String database) {
        Properties props = connectionProperties();
        String user = props.getProperty("user", "");
        String password = props.getProperty("password", "");
        String adminUrl = withDatabase(props.getProperty("url"), "");
        try (Connection connection = DriverManager.getConnection(adminUrl, user, password);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS `" + database
                    + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
        } catch (SQLException e) {
            throw new IllegalStateException("准备隔离测试库失败：" + database, e);
        }
        return new TestDatabase(withDatabase(props.getProperty("url"), database), user, password);
    }

    /** 创建隔离测试库并执行 {@code db/schema/} 下的指定建表脚本（脚本里的 USE/CREATE DATABASE 跳过）。 */
    public static TestDatabase openIsolated(String database, String schemaScriptName) {
        TestDatabase target = openIsolated(database);
        String script;
        try {
            script = Files.readString(schemaScript(schemaScriptName), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读不了建表脚本：" + schemaScriptName, e);
        }
        try (Connection connection = DriverManager.getConnection(target.url(), target.user(), target.password());
             Statement statement = connection.createStatement()) {
            for (String sql : splitStatements(script)) {
                String upper = sql.toUpperCase(java.util.Locale.ROOT);
                if (upper.startsWith("USE ") || upper.startsWith("CREATE DATABASE")) {
                    continue;
                }
                statement.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("初始化隔离测试库失败（" + database + " <- " + schemaScriptName
                    + "）", e);
        }
        return target;
    }

    private static Path schemaScript(String schemaScriptName) {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> candidates = List.of(
                cwd.resolve("db").resolve("schema").resolve(schemaScriptName),
                cwd.resolve("..").resolve("db").resolve("schema").resolve(schemaScriptName),
                cwd.resolve("mainserver").resolve("..").resolve("db").resolve("schema").resolve(schemaScriptName));
        for (Path candidate : candidates) {
            Path normalized = candidate.normalize();
            if (Files.isRegularFile(normalized)) {
                return normalized;
            }
        }
        throw new IllegalStateException("找不到建表脚本 " + schemaScriptName + "，试过：" + candidates);
    }

    private static List<String> splitStatements(String text) {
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

    public static String withDatabase(String url, String database) {
        if (blank(url)) {
            throw new IllegalStateException("配置里没有 url");
        }
        int query = url.indexOf('?');
        String base = query < 0 ? url : url.substring(0, query);
        String suffix = query < 0 ? "" : url.substring(query);
        int scheme = base.indexOf("//");
        int slash = base.indexOf('/', scheme < 0 ? 0 : scheme + 2);
        return (slash < 0 ? base + "/" : base.substring(0, slash + 1)) + database + suffix;
    }

    private static Properties load(String path, boolean resource) {
        Path file = Path.of(path);
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("数据库配置文件不存在：" + path);
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            props.load(in);
        } catch (IOException e) {
            throw new IllegalStateException("读取数据库配置失败：" + path, e);
        }
        String driver = blank(props.getProperty("driver"))
                ? "org.mariadb.jdbc.Driver"
                : props.getProperty("driver").trim();
        try {
            Class.forName(driver);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("JDBC 驱动不在 classpath：" + driver, e);
        }
        return props;
    }

    private static String normalizeUrl(String url) {
        if (url.startsWith("jdbc:mysql:") && !url.contains("permitMysqlScheme")) {
            return url + (url.contains("?") ? "&" : "?") + "permitMysqlScheme=true";
        }
        return url;
    }

    private static Path firstExisting(Path... candidates) {
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate.toAbsolutePath().normalize())) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        return null;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
