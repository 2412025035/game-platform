package com.zyd.game.gameserver.zone.config;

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
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

import static org.junit.Assert.*;

/**
 * {@link ZoneLoader.ZoneConfigRow} 在<b>真实数据库</b>上的映射契约。
 *
 * <h2>为什么必须带库测</h2>
 * 它做的是"按结果集元数据扫动态列 + 按列存在性决定可选列"，这两件事<b>只有真驱动能给出</b>
 * （{@code getColumnLabel} 的大小写、{@code tinyint} 读成 {@code 1} 而不是 {@code true}）。
 * 用假 {@code ResultSet} 测只能证明"我写的 if 分支会走"，证明不了"库里的列真的能对上"。
 *
 * <h2>它钉住的三条</h2>
 * <ol>
 *   <li>{@code HostPort4<用途>} 两列仍留在夹具里（历史列），但代码<b>不读</b>它们 ——
 *       归属改由 {@code ZoneResource.NodeId} 决定（2026-12-02，Stage 5 A1）；</li>
 *   <li>可选列：{@code ZoneConfigLegacy} 没有 {@code ZoneDisplayId} / {@code EnableLimitRegister} /
 *       {@code UserDbAlias}，读它必须回落（展示编号 = zoneId、不限制注册、玩家库按默认命名），
 *       而不是抛"列不存在"；</li>
 *   <li>{@code IsUsing} 是 {@code tinyint}：{@code 1} 必须是 {@code true}
 *       （{@code Boolean.parseBoolean("1")} 是 false —— 配置缓存那次踩过）。</li>
 * </ol>
 *
 * <h2>缺省跳过</h2>
 * 驱动不进 pom（MySQL Connector/J 是 GPL-2.0），用 {@code -Dplatform.db.properties=<仓库外文件>} 开启。
 */
public class ZoneConfigRowTest {

    private static final String PROPERTY = "platform.db.properties";

    /** 测试库名，与 {@code platform/db/test-fixtures/97-platform_test_zone_runtime.fixture.sql} 保持一致。 */
    private static final String FIXTURE_DATABASE = "platform_test_zone_runtime";

    private static final String FIXTURE_SCRIPT = "97-platform_test_zone_runtime.fixture.sql";

    private static DataSource dataSource;

    private static Jdbc jdbc;

    @BeforeClass
    public static void openDatabase() {
        Properties properties = loadProperties();
        String url = properties.getProperty("url");
        String user = properties.getProperty("user");
        String password = properties.getProperty("password");
        ensureFixtureSchema(new DriverManagerDataSource(url, user, password));
        dataSource = new DriverManagerDataSource(withDatabase(url, FIXTURE_DATABASE), user, password);
        jdbc = new Jdbc(dataSource);
    }

    @Before
    public void cleanTables() {
        jdbc.update("DELETE FROM ZoneConfig");
        jdbc.update("DELETE FROM ZoneConfigLegacy");
        jdbc.update("DELETE FROM ZoneResource");
        jdbc.update("DELETE FROM ZoneMergeRecord");
    }

    @Test
    public void readsAllColumnsAndIgnoresLegacyHostPortColumns() throws SQLException {
        jdbc.update("INSERT INTO ZoneConfig (ZoneId, Name, ZoneDisplayId, ZoneResourceId, OpenDateTime, IsUsing,"
                        + " EnableLimitRegister, CurRegisterCount, MaxRegisterCount, MaxOnlineCount,"
                        + " DisplayStartDateTime, DisplayEndDateTime, RunStartDateTime, RunEndDateTime,"
                        + " StateExpression, MarkExpression, Tags, BatchId, UserDbAlias,"
                        + " HostPort4MainServer, HostPort4MainApp)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                7, "s7", 8, 70, "2026-11-01 09:00:00", 1, 1, 3, 1000, 5000,
                "2020-01-01 00:00:00", "2030-12-31 00:00:00", "2020-01-01 00:00:00", "2030-12-01 00:00:00",
                "state-expr", "mark-expr", "t1#t2", 3, "user_shared",
                "10.0.0.1:9000,10.0.0.2:9000", "10.0.0.3:8000");

        ZoneConfig config = queryOne("SELECT *,NOW() AS NowDateTime FROM ZoneConfig WHERE ZoneId = ?", 7);

        assertEquals(7, config.getZoneId());
        assertEquals("s7", config.getName());
        assertEquals("配了展示编号就用配的", 8, config.getZoneDisplayId());
        assertEquals(70, config.getZoneResourceId());
        assertEquals("tinyint 的 1 必须是 true（Boolean.parseBoolean(\"1\") 是 false）",
                true, config.isUsing());
        assertTrue("EnableLimitRegister=1 要读到", config.enableLimitRegister());
        assertEquals(3, config.getCurRegisterCount());
        assertEquals(1000, config.getMaxRegisterCount());
        assertEquals(5000, config.getMaxOnlineCount());
        assertEquals("state-expr", config.getStateExpression());
        assertEquals("mark-expr", config.getMarkExpression());
        assertEquals("Tags 按 # 拆", new java.util.LinkedHashSet<String>(Arrays.asList("t1", "t2")), config.getTags());
        assertEquals(3, config.getBatchId());
        assertEquals("UserDbAlias 要读到（显式覆写玩家库）", "user_shared", config.getUserDbAlias());
        assertTrue("用库时间判断运行期（夹具把运行窗口放宽到 2020–2030，避免用例随日期漂移）",
                config.isAtRunTime());
        assertNotNull("NOW() 必须被读进来（不是 null）", config.getOpenDateTime());
        // 用显式时间点断言，不用当前时钟：否则这条用例会随日期漂移（今天 11-12 是第 12 天）。
        long sameDayMorning = java.time.LocalDateTime.of(2026, 11, 1, 10, 0)
                .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        assertEquals("开服 2026-11-01 09:00，当天 10:00 算第 1 天", 1, config.getOpenDays(sameDayMorning));
    }

    @Test
    public void legacyTableWithoutOptionalColumnsFallsBack() throws SQLException {
        jdbc.update("INSERT INTO ZoneConfigLegacy (ZoneId, Name, ZoneResourceId, OpenDateTime, IsUsing,"
                        + " CurRegisterCount, MaxRegisterCount, MaxOnlineCount,"
                        + " DisplayStartDateTime, DisplayEndDateTime, RunStartDateTime, RunEndDateTime,"
                        + " StateExpression, MarkExpression, Tags, BatchId, HostPort4MainServer)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                9, "s9", 90, "2026-11-01 09:00:00", 1, 0, 1000, 2000,
                "2020-01-01 00:00:00", "2030-12-31 00:00:00", "2020-01-01 00:00:00", "2030-12-01 00:00:00",
                "", "", "", 0, "");

        ZoneConfig config = queryOne("SELECT *,NOW() AS NowDateTime FROM ZoneConfigLegacy WHERE ZoneId = ?", 9);

        assertEquals("没有 ZoneDisplayId 列时回落到 zoneId", 9, config.getZoneDisplayId());
        assertFalse("没有 EnableLimitRegister 列时不限制注册", config.enableLimitRegister());
        assertNull("没有 UserDbAlias 列时按 user_z<zoneId> 推导（返回 null）", config.getUserDbAlias());
    }

    @Test
    public void emptyTagsBecomeEmpty() throws SQLException {
        jdbc.update("INSERT INTO ZoneConfig (ZoneId, Name, IsUsing, Tags, HostPort4MainServer)"
                + " VALUES (?,?,?,?,?)", 11, "s11", 0, "", "");

        ZoneConfig config = queryOne("SELECT *,NOW() AS NowDateTime FROM ZoneConfig WHERE ZoneId = ?", 11);

        assertTrue("Tags 空串 → 空集合", config.getTags().isEmpty());
        assertFalse("IsUsing=0 → 停用", config.isUsing());
    }

    @Test
    public void missingRowYieldsNoResult() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT *,NOW() AS NowDateTime FROM ZoneConfig WHERE ZoneId = ?")) {
            statement.setInt(1, 404);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertFalse("没有这一行时不要造一个默认配置出来", resultSet.next());
            }
        }
    }

    private static ZoneConfig queryOne(String sql, int zoneId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, zoneId);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertTrue("夹具行必须存在：zoneId=" + zoneId, resultSet.next());
                ZoneConfig config = ZoneLoader.ZoneConfigRow.from(resultSet);
                assertNull("映射阶段还不挂合服单元配置（由加载器回填）", config.getResourceConfig());
                return config;
            }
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
            throw new IllegalStateException("<ZoneConfigRowTest> properties 里没有 url");
        }
        int slash = url.lastIndexOf('/');
        int query = url.indexOf('?', slash);
        String suffix = query < 0 ? "" : url.substring(query);
        return url.substring(0, slash + 1) + database + suffix;
    }

    private static void ensureFixtureSchema(DataSource base) {
        String sql;
        try {
            sql = Files.readString(fixtureScript(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读不了夹具脚本：" + fixtureScript(), e);
        }
        try (Connection connection = base.getConnection();
             Statement statement = connection.createStatement()) {
            for (String raw : sql.split(";")) {
                String trimmed = stripComments(raw);
                if (!trimmed.isEmpty()) {
                    statement.execute(trimmed);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("建夹具库失败（检查 properties 指向的账号是否有 CREATE 权限）", e);
        }
    }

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
