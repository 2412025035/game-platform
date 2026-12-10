package com.zyd.game.gm.tablerefresh;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

/**
 * <b>读表刷库的真库端到端</b>：两张列结构完全不同的表，各自整表替换。
 *
 * <h2>为什么必须连真库</h2>
 * 这个功能的核心是「按目标表的<b>真实列</b>写入」：列名大小写、类型转换、保留字反引号、
 * {@code DELETE} 的受影响行数、批量 {@code INSERT} 的占位符个数 ——
 * 这些只有真驱动能回答。假库（H2 之类）在 {@code information_schema} 的形状上也不一样。
 *
 * <h2>夹具</h2>
 * 用例自建 {@code platform_test_tablerefresh} 库，并建两张结构不同的表；
 * {@code table_reload_log} 用平台表的建表脚本在同一库里建。缺 {@code -Dplatform.db.properties} 时整类跳过。
 */
class TableReloadServiceDbTest {

    private static final String PROPERTY = "platform.db.properties";

    private static final String SCHEMA_SCRIPT = "11-platform_config.schema.sql";

    private static final String DATABASE = "platform_test_tablerefresh";

    private static final String ENV = "dev";

    private static Jdbc jdbc;

    private static TableReloadService service;

    @BeforeAll
    static void openDatabase() throws IOException {
        jdbc = openFixtureDatabase();
        createTargetTables(jdbc);
        GmTableReloadProperties properties = new GmTableReloadProperties(
                true, null, List.of("activity_a_param", "activity_b_param"), 1024L * 1024);
        // 记录表与数据表在同一个夹具库里，所以两个连接都指它（生产上分别是平台库与业务库）。
        service = new TableReloadService(jdbc, jdbc, properties, ENV);
    }

    @BeforeEach
    void cleanTables() {
        jdbc.update("DELETE FROM activity_a_param");
        jdbc.update("DELETE FROM activity_b_param");
        jdbc.update("DELETE FROM table_reload_log");
    }

    @Test
    void dryRunValidatesAndPlansWithoutWriting() throws IOException {
        jdbc.update("INSERT INTO activity_a_param (Id, ParamValue, Note) VALUES (1, 'old', 'x')");

        TableReloadService.ReloadResult result = service.reload("alice",
                List.of(file("activity_a_param.json", """
                        [{"Id": 2, "ParamValue": "new"}]
                        """)), "", true);

        assertFalse(result.applied());
        assertEquals(1, result.plans().size());
        assertEquals(1, result.plans().get(0).rowsToWrite());
        assertEquals(1, result.plans().get(0).rowsToDelete(), "整表替换要告诉人「会删掉几行」");
        assertEquals(1, count("activity_a_param"), "试运行不能动数据");
        assertEquals(0, count("table_reload_log"));
    }

    @Test
    void replaceSwapsTheWholeTableAndLogsIt() throws IOException {
        jdbc.update("INSERT INTO activity_a_param (Id, ParamValue, Note) VALUES (1, 'old', 'x')");

        TableReloadService.ReloadResult result = service.reload("alice",
                List.of(file("activity_a_param.json", """
                        [{"Id": 7, "ParamValue": "new", "Note": "a"},
                         {"Id": 8, "ParamValue": "new2", "Note": null}]
                        """)), "活动改版", false);

        assertTrue(result.applied());
        assertEquals(1, result.okCount());
        assertEquals(2, result.outcomes().get(0).rowsWritten());
        assertEquals(1, result.outcomes().get(0).rowsDeleted(), "旧的那一行要被删掉");
        assertEquals(2, count("activity_a_param"), "整表替换：只剩文件里的两行");
        assertEquals("new", value("activity_a_param", "ParamValue", 7));
        assertEquals(1, count("table_reload_log"), "每张表一条记录");

        List<Object[]> log = jdbc.query(
                "SELECT TargetTable, RowsWritten, RowsDeleted, Operator, Reason FROM table_reload_log",
                rs -> new Object[] {rs.getString(1), rs.getInt(2), rs.getInt(3),
                        rs.getString(4), rs.getString(5)});
        assertEquals("activity_a_param", log.get(0)[0]);
        assertEquals(2, log.get(0)[1]);
        assertEquals(1, log.get(0)[2]);
        assertEquals("alice", log.get(0)[3]);
        assertEquals("活动改版", log.get(0)[4]);
    }

    @Test
    void twoTablesWithDifferentColumnCountsInOneUpload() throws IOException {
        // 这正是用户的场景：一个活动多张表，每张表字段数不同。
        TableReloadService.ReloadResult result = service.reload("alice", List.of(
                file("activity_a_param.json", "[{\"Id\": 1, \"ParamValue\": \"v\"}]"),
                file("activity_b_param.json", """
                        [{"Id": 1, "OpenCost": 100, "MaxLevel": 80, "DropRate": 0.05, "Enabled": true}]
                        """)), "", false);

        assertEquals(2, result.okCount(), "两张表都要刷成功：" + result.outcomes());
        assertEquals(1, count("activity_a_param"));
        assertEquals(1, count("activity_b_param"));
        assertEquals(100, jdbc.query("SELECT OpenCost FROM activity_b_param",
                rs -> rs.getInt(1)).get(0).intValue());
        assertEquals(1, jdbc.query("SELECT Enabled FROM activity_b_param",
                rs -> rs.getInt(1)).get(0).intValue(), "true 落成 1");
        assertEquals(2, count("table_reload_log"), "两张表两条记录");
    }

    @Test
    void tableNotInWhitelistIsRejectedBeforeAnyWrite() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.reload("alice", List.of(
                        file("activity_a_param.json", "[{\"Id\": 1, \"ParamValue\": \"v\"}]"),
                        file("player_item.json", "[{\"Id\": 1}]")), "", false));

        assertTrue(e.getMessage().contains("player_item"), e.getMessage());
        assertTrue(e.getMessage().contains("白名单"), e.getMessage());
        assertEquals(0, count("activity_a_param"), "整体拒绝：一张表都不许刷");
        assertEquals(0, count("table_reload_log"));
    }

    @Test
    void unknownColumnFailsBeforeAnyWrite() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.reload("alice", List.of(
                        file("activity_a_param.json", "[{\"Id\": 1, \"NoSuchColumn\": \"v\"}]")), "", false));

        assertTrue(e.getMessage().contains("NoSuchColumn"), e.getMessage());
        assertEquals(0, count("activity_a_param"));
    }

    @Test
    void missingRequiredColumnFailsBeforeAnyWrite() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.reload("alice", List.of(
                        file("activity_a_param.json", "[{\"Id\": 1}]")), "", false));

        assertTrue(e.getMessage().contains("ParamValue"), e.getMessage());
        assertEquals(0, count("activity_a_param"));
    }

    @Test
    void emptyFileEmptiesTheTable() throws IOException {
        // 空数组是合法输入：它表达的正是「这张表现在应该没有行」。
        jdbc.update("INSERT INTO activity_a_param (Id, ParamValue) VALUES (1, 'old')");

        TableReloadService.ReloadResult result = service.reload("alice", List.of(
                file("activity_a_param.json", "[]")), "清空", false);

        assertEquals(1, result.okCount(), "空数组不该被当成错误：" + result.outcomes());
        assertEquals(0, count("activity_a_param"));
    }

    // ================= 夹具 =================

    private static TableReloadService.UploadedFile file(String name, String content) {
        return new TableReloadService.UploadedFile(name, content.getBytes(StandardCharsets.UTF_8));
    }

    private static int count(String table) {
        return jdbc.query("SELECT COUNT(*) AS C FROM " + table, rs -> rs.getInt("C")).get(0);
    }

    private static Object value(String table, String column, int id) {
        return jdbc.query("SELECT " + column + " FROM " + table + " WHERE Id = ?",
                rs -> rs.getObject(1), id).get(0);
    }

    private static void createTargetTables(Jdbc jdbc) {
        jdbc.update("CREATE TABLE IF NOT EXISTS activity_a_param ("
                + " Id BIGINT NOT NULL,"
                + " ParamValue VARCHAR(128) NOT NULL,"
                + " Note VARCHAR(255) NULL,"
                + " PRIMARY KEY (Id)"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        // 三列数值 + 一列布尔 + 一列可空：与 activity_a_param 的列数、类型都不同。
        jdbc.update("CREATE TABLE IF NOT EXISTS activity_b_param ("
                + " Id BIGINT NOT NULL,"
                + " OpenCost INT NOT NULL DEFAULT 0,"
                + " MaxLevel INT NOT NULL DEFAULT 0,"
                + " DropRate DECIMAL(10,4) NOT NULL DEFAULT 0,"
                + " Enabled TINYINT NOT NULL DEFAULT 1,"
                + " Memo VARCHAR(255) NULL,"
                + " PRIMARY KEY (Id)"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
    }

    private static Jdbc openFixtureDatabase() throws IOException {
        Properties properties = loadProperties();
        String url = properties.getProperty("url");
        String user = properties.getProperty("user");
        String password = properties.getProperty("password");
        // 先用「基础 URL」建库（目标库此时还不存在，连不上它），再连到目标库执行建表脚本。
        DriverManagerDataSource base = new DriverManagerDataSource(url, user, password);
        createDatabase(base);
        DriverManagerDataSource fixture = new DriverManagerDataSource(
                withDatabase(url, DATABASE), user, password);
        runSchemaScript(fixture);
        return new Jdbc(fixture);
    }

    private static Properties loadProperties() {
        String path = System.getProperty(PROPERTY);
        Assumptions.assumeTrue(path != null && !path.isBlank(),
                "未提供 -D" + PROPERTY + "，跳过真实库用例");
        Assumptions.assumeTrue(Files.isRegularFile(Path.of(path)), "properties 文件不存在：" + path);
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            properties.load(in);
        } catch (IOException e) {
            Assumptions.assumeTrue(false, "读不了 properties：" + path + " -> " + e);
        }
        try {
            Class.forName(properties.getProperty("driver", "org.mariadb.jdbc.Driver"));
        } catch (ClassNotFoundException e) {
            Assumptions.assumeTrue(false, "JDBC 驱动不在 classpath -> " + e);
        }
        return properties;
    }

    private static String withDatabase(String url, String database) {
        if (url == null || url.isEmpty()) {
            throw new IllegalStateException("properties 里没有 url");
        }
        int slash = url.lastIndexOf('/');
        int query = url.indexOf('?', slash);
        String suffix = query < 0 ? "" : url.substring(query);
        return url.substring(0, slash + 1) + database + suffix;
    }

    /** 建夹具库；必须先连到「不带库名」的基础实例，否则目标库还不存在时连不上。 */
    private static void createDatabase(DriverManagerDataSource base) {
        try (Connection connection = base.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS `" + DATABASE
                    + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
        } catch (SQLException e) {
            throw new IllegalStateException("建夹具库失败（检查账号是否有 CREATE 权限）", e);
        }
    }

    /** 在夹具库里执行平台表脚本（拿到 {@code table_reload_log}）。 */
    private static void runSchemaScript(DriverManagerDataSource fixture) throws IOException {
        String script = Files.readString(schemaScript(), StandardCharsets.UTF_8);
        try (Connection connection = fixture.getConnection();
             Statement statement = connection.createStatement()) {
            for (String raw : script.split(";")) {
                String trimmed = stripComments(raw);
                if (trimmed.isEmpty()
                        || trimmed.toUpperCase(java.util.Locale.ROOT).startsWith("USE ")) {
                    continue;
                }
                statement.execute(trimmed);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("建表脚本执行失败", e);
        }
    }

    private static Path schemaScript() {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> candidates = List.of(
                cwd.resolve("db").resolve("schema").resolve(SCHEMA_SCRIPT),
                cwd.resolve("..").resolve("db").resolve("schema").resolve(SCHEMA_SCRIPT),
                cwd.resolve("..").resolve("..").resolve("db").resolve("schema").resolve(SCHEMA_SCRIPT));
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate.normalize())) {
                return candidate.normalize();
            }
        }
        throw new IllegalStateException("找不到建表脚本 " + SCHEMA_SCRIPT + "，试过：" + candidates);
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
}
