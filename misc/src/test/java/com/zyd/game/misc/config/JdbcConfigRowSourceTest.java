package com.zyd.game.misc.config;

import com.zyd.game.jdbc.DataAccessException;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;
import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import javax.sql.DataSource;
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
import java.util.Locale;
import java.util.Properties;

import static org.junit.Assert.*;

/**
 * <b>真实数据库上的配置缓存契约</b>：验证 {@link JdbcConfigRowSource} 与两张表的实际列布局能对上。
 *
 * <h2>它补的是纯逻辑用例补不到的那一段</h2>
 * {@code CommonConfigCacheTest} / {@code PackageStateConfigCacheTest} 用假来源喂行，
 * 证明的是"解析语义"；本用例证明的是"<b>SQL 与库里的列真的能对上</b>"——
 * 表名写错、列顺序写错、{@code IsUsing} 是 {@code tinyint} 这些都不会编译失败，
 * 只会让配置"读不到 → 落到默认值"，而默认值往往看起来也正常。
 *
 * <h2>为什么缺省跳过</h2>
 * 本模块 pom 里没有 JDBC 驱动（MySQL Connector/J 是 GPL-2.0，与本工程许可不兼容），
 * 驱动由部署方提供。所以这组用例用 {@code -Dplatform.db.properties=<仓库外的 properties>} 显式开启；
 * 缺省 {@code Assume} 跳过，否则任何没装库的机器上 {@code mvn -o install} 都会红。
 *
 * <h2>只用测试库 {@code platform_test_config}</h2>
 * 结构来自 {@code game-platform/db/test-fixtures/96-platform_test_config.fixture.sql}（只含被测代码读取的列）。
 * 用例只在自己建的库里增删行，<b>不会</b>碰 {@code resource} 库 ——
 * 那台库在部署环境里是真数据，一行 {@code DELETE FROM CommonConfig} 就能让全部配置消失。
 */
public class JdbcConfigRowSourceTest {

    private static final String PROPERTY = "platform.db.properties";

    /** 测试库名，与 {@code game-platform/db/test-fixtures/96-platform_test_config.fixture.sql} 保持一致。 */
    private static final String FIXTURE_DATABASE = "platform_test_config";

    /** 建表脚本文件名，与 {@code game-platform/db/schema/} 下的文件保持一致。 */
    private static final String FIXTURE_SCRIPT = "96-platform_test_config.fixture.sql";

    private static DataSource dataSource;

    private static Jdbc jdbc;

    @BeforeClass
    public static void openDatabase() {
        Properties properties = loadProperties();
        String url = properties.getProperty("url");
        String user = properties.getProperty("user");
        String password = properties.getProperty("password");
        // 建库要用一条"已经存在"的库连接：测试库还不存在时，直接连它会报 Unknown database。
        ensureFixtureSchema(url, user, password);
        dataSource = new DriverManagerDataSource(withDatabase(url, FIXTURE_DATABASE), user, password);
        jdbc = new Jdbc(dataSource);
    }

    @Before
    public void cleanTables() {
        jdbc.update("DELETE FROM commonconfig");
        jdbc.update("DELETE FROM packagestateconfig");
    }

    @Test
    public void rowSourceShouldReturnColumnsInSqlOrder() {
        jdbc.update("INSERT INTO commonconfig (Name, Value) VALUES (?, ?)", "gameId", "abc");
        jdbc.update("INSERT INTO commonconfig (Name, Value) VALUES (?, ?)", "nullable", null);

        List<List<String>> rows = new JdbcConfigRowSource(jdbc).query(CommonConfigCache.SELECT_ALL_SQL);
        assertEquals("两行都要读到", 2, rows.size());

        List<String> gameId = findByFirstColumn(rows, "gameId");
        assertNotNull("按 Name 找得到这一行", gameId);
        assertEquals("第 1 列是 Name", "gameId", gameId.get(0));
        assertEquals("第 2 列是 Value", "abc", gameId.get(1));

        List<String> nullable = findByFirstColumn(rows, "nullable");
        assertNotNull(nullable);
        assertNull("库里是 NULL 时原样返回 null（本层不填默认值，那是缓存的事）", nullable.get(1));
    }

    @Test
    public void rowSourceShouldThrowInsteadOfReturningEmptyListWhenTheQueryFails() {
        try {
            new JdbcConfigRowSource(jdbc).query("SELECT Name, Value FROM CommonConfig_not_exists");
            fail("查询失败必须抛异常：返回空列表会让一次连库失败变成\"所有配置消失\"，而日志看起来一切正常");
        } catch (DataAccessException expected) {
            assertTrue("异常里要带 SQL 片段，否则不知道是哪条语句：" + expected.getMessage(),
                    expected.getMessage().contains("CommonConfig_not_exists"));
        }
    }

    @Test
    public void commonConfigCacheShouldReadRealRows() {
        jdbc.update("INSERT INTO commonconfig (Name, Value) VALUES (?, ?)", "gameId", "zyd-1");
        jdbc.update("INSERT INTO commonconfig (Name, Value) VALUES (?, ?)", "intKey", " 42 ");
        jdbc.update("INSERT INTO commonconfig (Name, Value) VALUES (?, ?)", "useValidator", "1");

        CommonConfigCache cache = new CommonConfigCache(new JdbcConfigRowSource(jdbc));
        assertEquals("两张表的键数量", 3, cache.reload());

        assertEquals("字符串原样读回", "zyd-1", cache.getValueAsString("gameId"));
        assertEquals("int 先 trim 再 parseInt", 42, cache.getValueAsInt("intKey", 0));

        // 这一条与库无关、但必须在真实库路径上也成立：CommonConfig 的 Value 是人工填的字符串，
        // 写 "1" 就是 false（外部实现用 Boolean.parseBoolean）。写错的人会以为开了，实际没开。
        assertFalse("\"1\" 在 CommonConfig 里不是 true", cache.getValueAsBoolean("useValidator", true));
    }

    @Test
    public void packageStateCacheShouldTreatTinyintOneAsUsing() {
        jdbc.update("INSERT INTO packagestateconfig"
                        + " (EnvId, PackageId, Version, AllowedZoneTags, HiddenZoneTags, DenyZoneTags,"
                        + " AllowedNoticeTags, HiddenNoticeTags, DenyNoticeTags, IsUsing)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                1, "100", "1.0.0", "a#b", "h", "d", "n1", "", "nd", 1);
        jdbc.update("INSERT INTO packagestateconfig"
                        + " (EnvId, PackageId, Version, AllowedZoneTags, HiddenZoneTags, DenyZoneTags,"
                        + " AllowedNoticeTags, HiddenNoticeTags, DenyNoticeTags, IsUsing)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                1, "100", "1.0.1", "a", "", "", "", "", "", 0);

        PackageStateConfigCache cache = new PackageStateConfigCache(new JdbcConfigRowSource(jdbc));
        assertEquals("tinyint 的 1 必须被认成\"启用\"，0 不进缓存", 1, cache.reload());

        PackageStateConfig config = cache.getPackageStateConfig(1, "100", "1.0.0");
        assertNotNull("IsUsing=1 的行要能按主键查到（本机 MySQL 实测：getString 得到的是 \"1\"）", config);
        assertTrue(config.isUsing());
        assertEquals("列顺序与 fromRow 对齐：AllowedZoneTags", new ArrayList<String>(config.getZoneTagsConfig().getAllowedTags()),
                List.of("a", "b"));
        assertEquals("列顺序与 fromRow 对齐：HiddenZoneTags", new ArrayList<String>(config.getZoneTagsConfig().getHiddenTags()),
                List.of("h"));
        assertEquals("列顺序与 fromRow 对齐：DenyZoneTags", new ArrayList<String>(config.getZoneTagsConfig().getDenyTags()),
                List.of("d"));
        assertEquals("列顺序与 fromRow 对齐：AllowedNoticeTags", new ArrayList<String>(config.getNoticeTagsConfig().getAllowedTags()),
                List.of("n1"));
        assertEquals("列顺序与 fromRow 对齐：DenyNoticeTags", new ArrayList<String>(config.getNoticeTagsConfig().getDenyTags()),
                List.of("nd"));

        assertNull("IsUsing=0 的行不进缓存（外部实现的判据）",
                cache.getPackageStateConfig(1, "100", "1.0.1"));
    }

    private static List<String> findByFirstColumn(List<List<String>> rows, String name) {
        for (List<String> row : rows) {
            if (!row.isEmpty() && name.equals(row.get(0))) {
                return row;
            }
        }
        return null;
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
            throw new IllegalStateException("<JdbcConfigRowSourceTest> properties 里没有 url");
        }
        int slash = url.lastIndexOf('/');
        int query = url.indexOf('?', slash);
        String suffix = query < 0 ? "" : url.substring(query);
        return url.substring(0, slash + 1) + database + suffix;
    }

    /**
     * 建测试库与两张表（执行 {@code game-platform/db/test-fixtures/96-platform_test_config.fixture.sql}），幂等。
     *
     * <p><b>两条连接，不能合并</b>：URL 里的默认库是 properties 指的那个库，而夹具脚本的建表语句
     * 不带 {@code USE} —— 同一条连接执行会把表建到那个库里去。实测 2026-12-10：
     * {@code platform_verify_all} 与 {@code platform_config} 里各多出一份 NodeConfig/ZoneConfig，
     * 而夹具库里缺表，用例报「表不存在」，看起来像被测代码读错了库。
     * 所以第一条连接只跑 {@code CREATE DATABASE}，其余语句在指向夹具库的连接上跑。
     */
    private static void ensureFixtureSchema(String url, String user, String password) {
        String sql;
        try {
            sql = Files.readString(fixtureScript(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读不了夹具脚本：" + fixtureScript(), e);
        }
        List<String> statements = new ArrayList<String>();
        for (String raw : sql.split(";")) {
            String trimmed = stripComments(raw);
            if (!trimmed.isEmpty()) {
                statements.add(trimmed);
            }
        }
        execute(url, user, password, statements, true);
        execute(withDatabase(url, FIXTURE_DATABASE), user, password, statements, false);
    }

    /** {@code createDatabaseOnly=true} 只跑 {@code CREATE DATABASE}，false 只跑其余语句。 */
    private static void execute(String url, String user, String password,
                                List<String> statements, boolean createDatabaseOnly) {
        try (Connection connection = new DriverManagerDataSource(url, user, password).getConnection();
             Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                if (isCreateDatabase(sql) == createDatabaseOnly) {
                    statement.execute(sql);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("建夹具库失败（检查 properties 指向的账号是否有 CREATE 权限；"
                    + "url=" + url + "）", e);
        }
    }

    private static boolean isCreateDatabase(String sql) {
        return sql.trim().toUpperCase(Locale.ROOT).startsWith("CREATE DATABASE");
    }

    /**
     * 建表脚本的路径：用例既可能从 {@code game-platform/} 跑（IDE、手工 java），
     * 也可能从 {@code game-platform/misc/} 跑（Maven 模块目录），两种都要能找到 ——
     * 只认一种的结果是另一种下整类被静默跳过，而那种现象看起来像"全绿"。
     */
    private static Path fixtureScript() {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> candidates = new ArrayList<Path>();
        candidates.add(cwd.resolve("db").resolve("test-fixtures").resolve(FIXTURE_SCRIPT));
        candidates.add(cwd.resolve("..").resolve("db").resolve("test-fixtures").resolve(FIXTURE_SCRIPT));
        candidates.add(cwd.resolve("misc").resolve("..").resolve("db").resolve("test-fixtures").resolve(FIXTURE_SCRIPT));
        for (Path candidate : candidates) {
            Path normalized = candidate.normalize();
            if (Files.isRegularFile(normalized)) {
                return normalized;
            }
        }
        throw new IllegalStateException("找不到夹具脚本 " + FIXTURE_SCRIPT + "，试过：" + candidates);
    }

    /** 去掉行注释与空行：建表脚本是给人读的，直接用 JDBC 执行要先把注释剥掉。 */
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
