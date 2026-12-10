package com.zyd.game.gameserver.zone.config;

import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.JdbcDb;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;
import org.junit.Assume;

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
 * 区服测试库（{@code platform_test_zone_runtime}）的<b>唯一打开方式</b>：建库 → 清表 → 插数据。
 *
 * <p><b>为什么抽出来</b>：{@code ZoneLoaderTest} 与 {@code ZoneHotReloadWithRealDatabaseTest} 都要这套准备。
 * 两份拷贝必然漂移 —— 测试样例表加了一列，只有一份被更新，另一份会以「字段不存在」的形式失败，
 * 而报错落在用例里、看起来像被测代码的错（本仓库有跨副本漂移的先例：
 * {@code actor-pool} 的 {@code ActorParityWithVirtualTest}）。
 *
 * <p><b>为什么是 {@link JdbcDb} 而不是 {@code DbManager}</b>：生产上 {@link ZoneLoader} 收的 {@link Db}
 * 来自 {@code DbManager}（由 {@code DbConfigInitial} 装配），而用例里不启动那条链（它要读
 * {@code msWorkspaceConfig.xml}）。{@link JdbcDb} 就是「一个 {@code DataSource} + 一组查询方法」，
 * 生产上的业务库走的也是它（只是 DataSource 换成 Hikari 池），不改变被测行为。
 *
 * <p><b>缺省跳过</b>：驱动不进 pom（MySQL Connector/J 是 GPL-2.0），用
 * {@code -Dplatform.db.properties=<仓库外文件>} 开启。没给 properties、文件不存在、驱动不在
 * classpath —— 三种情况都走 {@link Assume}（跳过），不报失败：这是「没准备环境」，不是「代码坏了」。
 *
 * <p><b>并发</b>：静态状态，只在单线程的用例里用；{@link #open()} 由各用例类的 {@code @BeforeClass}
 * 调用一次。两个用例类各自调用一次是安全的（操作是幂等的建库 + 覆盖式插数据）。
 *
 * <p><b>它不碰 {@code resource} 库</b>：库名硬编码为测试库，{@code test-fixtures/97-platform_test_zone_runtime.fixture.sql}
 * 里的表也都在测试库内 —— 任何用例都不可能写到部署方的真实区服表。
 */
final class ZoneFixtureDatabase {

    private static final String PROPERTY = "platform.db.properties";

    private static final String FIXTURE_DATABASE = "platform_test_zone_runtime";

    private static final String FIXTURE_SCRIPT = "97-platform_test_zone_runtime.fixture.sql";

    private static Jdbc jdbc;

    private static Db db;

    private ZoneFixtureDatabase() {
    }

    /** 建库（幂等）+ 指向测试库；未提供 properties 时整类跳过。 */    static void open() {
        Properties properties = loadProperties();
        String url = properties.getProperty("url");
        String user = properties.getProperty("user");
        String password = properties.getProperty("password");
        ensureFixtureSchema(url, user, password);
        jdbc = new Jdbc(new DriverManagerDataSource(withDatabase(url, FIXTURE_DATABASE), user, password));
        db = new JdbcDb(FIXTURE_DATABASE,
                new DriverManagerDataSource(withDatabase(url, FIXTURE_DATABASE), user, password));
    }

    static Jdbc jdbc() {
        requireOpen();
        return jdbc;
    }

    /**
     * 只建夹具库与表（幂等），不打开 {@link #jdbc()}。
     *
     * <p>{@code ZoneConfigRowTest} 用它：那个用例自己搭 {@link Jdbc}，但夹具脚本只能有一份 ——
     * 两份拷贝在 2026-12-10 已经漂移过一次（一份按 properties 的默认库建表，另一份没有）。
     */
    static void ensureSchema(String url, String user, String password) {
        ensureFixtureSchema(url, user, password);
    }

    static Db db() {
        requireOpen();
        return db;
    }

    /** 清空全部测试样例表。<b>按用例逐个调</b>（`@Before`），否则断言会随执行顺序变化。 */
    static void clean() {
        requireOpen();
        jdbc.update("DELETE FROM zoneconfig");
        jdbc.update("DELETE FROM zoneconfiglegacy");
        jdbc.update("DELETE FROM zoneunit");
        jdbc.update("DELETE FROM zonemergerecord");
        jdbc.update("DELETE FROM zonestate");
    }

    static void insertResource(int id, String zoneDbName, String redis) {
        requireOpen();
        jdbc.update("INSERT INTO zoneunit (ZoneUnitId, ZoneDbName, RedisNodeNames)"
                + " VALUES (?,?,?)", id, zoneDbName, redis);
    }

    /**
     * 插一个区服。运行期取 2020–2030，所以「是否在运行期」与当前时钟无关 ——
     * 用真实时钟算窗口是定时炸弹（2026-11-13 踩过：机器时间一变，用例就红）。
     */
    static void insertZone(int zoneId, String name, int zoneUnitId, boolean using) {
        requireOpen();
        jdbc.update("INSERT INTO zoneconfig (ZoneId, Name, ZoneUnitId, OpenDateTime, IsUsing,"
                        + " MaxOnlineCount, MaxRegisterCount, DisplayStartDateTime, DisplayEndDateTime,"
                        + " RunStartDateTime, RunEndDateTime, Tags, HostPort4MainServer)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                zoneId, name, zoneUnitId, "2026-11-01 09:00:00", using ? 1 : 0,
                5000, 1000, "2020-01-01 00:00:00", "2030-12-31 00:00:00",
                "2020-01-01 00:00:00", "2030-12-01 00:00:00", "t1#t2", "10.0.0.1:9000");
    }

    private static void requireOpen() {
        if (jdbc == null) {
            throw new IllegalStateException("<ZoneFixtureDatabase> 还没 open()："
                    + "每个用例类都要在自己的 @BeforeClass 里调一次");
        }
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

    private static String withDatabase(String url, String database) {
        if (url == null || url.isEmpty()) {
            throw new IllegalStateException("<ZoneFixtureDatabase> properties 里没有 url");
        }
        int slash = url.lastIndexOf('/');
        int query = url.indexOf('?', slash);
        String suffix = query < 0 ? "" : url.substring(query);
        return url.substring(0, slash + 1) + database + suffix;
    }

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
        // 两条连接，不能合并成一条：URL 里的默认库是 properties 指的那个库（部署方的库或合并验证库），
        // 而夹具脚本里的建表语句不带 USE，同一条连接执行会把表建到那个库里去。
        // 实测 2026-12-10：合并验证库里多出 ZoneUnit / ZoneConfig / ZoneState，夹具库反而缺表，
        // 用例报 Table 'platform_test_zone_runtime.zoneunit' doesn't exist —— 报错落在用例上，
        // 看起来像被测代码读错库。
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
        return sql.trim().toUpperCase(java.util.Locale.ROOT).startsWith("CREATE DATABASE");
    }

    /**
     * 找建表脚本：{@code mvn} 从模块目录跑（{@code ../db}）与从聚合根跑（{@code db}）都要能找到。
     */
    private static Path fixtureScript() {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> candidates = new ArrayList<Path>();
        candidates.add(cwd.resolve("db").resolve("test-fixtures").resolve(FIXTURE_SCRIPT));
        candidates.add(cwd.resolve("..").resolve("db").resolve("test-fixtures").resolve(FIXTURE_SCRIPT));
        candidates.add(cwd.resolve("mainserver").resolve("..").resolve("db").resolve("test-fixtures").resolve(FIXTURE_SCRIPT));
        for (Path candidate : candidates) {
            Path normalized = candidate.normalize();
            if (Files.isRegularFile(normalized)) {
                return normalized;
            }
        }
        throw new IllegalStateException("找不到夹具脚本 " + FIXTURE_SCRIPT + "，试过：" + candidates);
    }

    /** 去掉注释行与空行：脚本用 {@code ;} 切分，注释里的分号会切出半条语句。 */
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
