package com.zyd.game.gm.configparam;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import com.zyd.game.misc.configparam.JdbcConfigParamStore;
import com.zyd.game.misc.configparam.publish.JdbcConfigParamBaseWriter;

/**
 * <b>参数一键发布的真库端到端</b>：GM 服务 → 真实写入器 → {@code config_param} + 发布记录 → 读回。
 *
 * <h2>为什么这条不能只靠假写入器</h2>
 * 假写入器只能证明「收到了一次调用」。只有真库能回答三件事：
 * <ul>
 * <li>{@code config_param.Version} 与 {@code config_param_publish.BatchVersion} 是否真的是<b>同一个数</b>
 * （两个数对不上时，事后按批次追责就断链了）；</li>
 * <li>「未变化的行不刷新 {@code UpdatedAtMs}」是否真的做到（读回时间戳才看得出来）；</li>
 * <li>被覆盖遮蔽的报告是否来自真实的合并规则（{@code JdbcConfigParamStore} 的撤销判定）。</li>
 * </ul>
 *
 * <h2>开启方式</h2>
 * {@code -Dplatform.db.properties=<仓库外 properties>}；用例自建
 * {@code platform_test_gm_parampublish} 库并执行 {@code db/schema/11-platform_config.schema.sql}，
 * <b>不会碰生产库</b>。缺省时整类跳过。
 */
class GmParamPublishDbTest {

    private static final String PROPERTY = "platform.db.properties";

    private static final String SCHEMA_SCRIPT = "11-platform_config.schema.sql";

    private static final String FIXTURE_DATABASE = "platform_test_gm_parampublish";

    private static final String ENV = "dev";

    private static final long NOW = 1_700_000_000_000L;

    private static Jdbc jdbc;

    @BeforeAll
    static void openDatabase() {
        jdbc = openFixtureDatabase();
    }

    @BeforeEach
    void cleanTables() {
        jdbc.update("DELETE FROM config_param");
        jdbc.update("DELETE FROM config_param_publish");
        jdbc.update("DELETE FROM config_override");
    }

    @Test
    void publishWritesBaseAndOneRecordWithTheSameBatch() throws IOException {
        GmParamPublishService service = service(List.of());

        GmParamPublishView view = service.publish("alice", "params.jsonl", jsonl(
                row("activity", "openCost", "180"),
                row("activity", "open", "1")), "活动预热", false, false);

        assertTrue(view.applied());
        assertNotNull(view.batchVersion());
        assertEquals(2, view.inserted());

        List<Long> baseVersions = jdbc.query(
                "SELECT DISTINCT Version FROM config_param WHERE Env = ?", rs -> rs.getLong(1), ENV);
        assertEquals(1, baseVersions.size(), "两行必须是同一个批次号");
        assertEquals(view.batchVersion(), baseVersions.get(0),
                "config_param.Version 与应答里的批次号必须一致");

        List<Object[]> records = jdbc.query(
                "SELECT BatchVersion, Source, RowsParsed, RowsWritten, Operator, Reason"
                        + " FROM config_param_publish WHERE Env = ?",
                rs -> new Object[] {rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4),
                        rs.getString(5), rs.getString(6)},
                ENV);
        assertEquals(1, records.size(), "一次发布一条记录");
        assertEquals(view.batchVersion(), records.get(0)[0]);
        assertEquals("params.jsonl", records.get(0)[1]);
        assertEquals(2, records.get(0)[2]);
        assertEquals(2, records.get(0)[3]);
        assertEquals("alice", records.get(0)[4]);
        assertEquals("活动预热", records.get(0)[5]);
    }

    @Test
    void secondPublishOnlyTouchesTheRowsThatChanged() throws IOException {
        GmParamPublishService first = service(List.of(), NOW);
        first.publish("alice", "v1.jsonl", jsonl(
                row("activity", "openCost", "200"),
                row("activity", "open", "1")), "", false, false);
        long firstUpdatedAt = updatedAt("activity", "open");

        GmParamPublishService second = service(List.of(), NOW + 60_000L);
        GmParamPublishView view = second.publish("alice", "v2.jsonl", jsonl(
                row("activity", "openCost", "180"),
                row("activity", "open", "1")), "调价", false, false);

        assertEquals(1, view.updated());
        assertEquals(1, view.unchanged(), "open 没变");
        assertEquals("180", value("activity", "openCost"));
        assertEquals(firstUpdatedAt, updatedAt("activity", "open"),
                "open 的值没变，它的 UpdatedAtMs 就不能被刷新（否则看不出这批改了什么）");
        assertTrue(updatedAt("activity", "openCost") > firstUpdatedAt);
        assertEquals(2, count("config_param_publish"), "两次真实发布两条记录");
    }

    @Test
    void republishingTheSameFileWritesNothingAndReportsUnchanged() throws IOException {
        GmParamPublishService service = service(List.of());
        byte[] content = jsonl(row("activity", "openCost", "180"));
        service.publish("alice", "params.jsonl", content, "", false, false);

        GmParamPublishView again = service.publish("alice", "params.jsonl", content, "", false, false);

        assertTrue(again.applied());
        assertEquals(1, again.unchanged());
        assertNull(again.batchVersion(), "没有变化就没有新批次");
        assertEquals(1, count("config_param_publish"), "没有变化就不该再写一条发布记录");
    }

    @Test
    void pruneDeletesExtraRowsAndRecordsHowMany() throws IOException {
        GmParamPublishService first = service(List.of());
        first.publish("alice", "v1.jsonl", jsonl(
                row("activity", "openCost", "200"),
                row("activity", "oldEvent", "1"),
                row("item", "keepMe", "7")), "", false, false);

        GmParamPublishService second = service(List.of());
        GmParamPublishView view = second.publish("alice", "v2.jsonl", jsonl(
                row("activity", "openCost", "180")), "下线旧活动", false, false);

        assertEquals(2, view.deleted(), "oldEvent 与 keepMe 都不在文件里，都要删");
        assertEquals(List.of("activity.oldEvent", "item.keepMe"), view.deletedKeys());
        assertEquals(1, count("config_param"), "删完只剩一行");
        assertEquals("180", value("activity", "openCost"));
        Integer rowsDeleted = jdbc.query(
                "SELECT RowsDeleted FROM config_param_publish WHERE Env = ? AND BatchVersion = ?",
                rs -> rs.getInt(1), ENV, view.batchVersion()).get(0);
        assertEquals(2, rowsDeleted.intValue(),
                "发布记录要写清这批删了几行（事后追责与对账都靠它）");
    }

    @Test
    void maskedReportComesFromTheRealMergeRules() throws IOException {
        // 覆盖不再有到期时刻（2026-12-10）：插一行只带 IsActive = 1 的覆盖即可。
        jdbc.update("INSERT INTO config_override"
                        + " (Env, TableName, ParamKey, ParamValue, Operator, Reason, CreatedAtMs, IsActive)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, 1)",
                ENV, "activity", "openCost", "150", "bob", "预置", NOW);
        GmParamPublishService service = service(List.of());

        GmParamPublishView view = service.publish("alice", "params.jsonl", jsonl(
                row("activity", "openCost", "180"),
                row("activity", "open", "1")), "", true, false);

        assertEquals(1, view.masked().size(), "只有 openCost 被覆盖遮蔽");
        assertTrue(view.masked().get(0).contains("bob"), view.masked().get(0));
        assertEquals(0, count("config_param"), "试运行不写库");
    }

    // ================= 夹具 =================

    private static GmParamPublishService service(List<String> peers) {
        return service(peers, NOW);
    }

    private static GmParamPublishService service(List<String> peers, long nowMs) {
        GmConfigParamProperties params =
                new GmConfigParamProperties(true, ENV, null, List.of());
        GmParamPublishProperties publish =
                new GmParamPublishProperties(true, List.of(), null, peers, "", 1000L);
        return new GmParamPublishService(params, publish,
                new JdbcConfigParamBaseWriter(jdbc), new JdbcConfigParamStore(jdbc, ENV),
                (peer, context) -> "ok", () -> nowMs);
    }

    private static String row(String table, String key, String value) {
        return "{\"table\":\"" + table + "\",\"key\":\"" + key + "\",\"value\":\"" + value + "\"}";
    }

    private static byte[] jsonl(String... lines) {
        return String.join("\n", lines).getBytes(StandardCharsets.UTF_8);
    }

    private static String value(String table, String key) {
        List<String> values = jdbc.query(
                "SELECT ParamValue FROM config_param WHERE Env = ? AND TableName = ? AND ParamKey = ?",
                rs -> rs.getString(1), ENV, table, key);
        return values.isEmpty() ? null : values.get(0);
    }

    private static long updatedAt(String table, String key) {
        return jdbc.query("SELECT UpdatedAtMs FROM config_param"
                        + " WHERE Env = ? AND TableName = ? AND ParamKey = ?",
                rs -> rs.getLong(1), ENV, table, key).get(0);
    }

    private static int count(String table) {
        return jdbc.query("SELECT COUNT(*) AS C FROM " + table, rs -> rs.getInt("C")).get(0);
    }

    private static Jdbc openFixtureDatabase() {
        Properties properties = loadProperties();
        String url = properties.getProperty("url");
        String user = properties.getProperty("user");
        String password = properties.getProperty("password");
        DriverManagerDataSource base = new DriverManagerDataSource(url, user, password);
        runSchemaScript(base);
        return new Jdbc(new DriverManagerDataSource(withDatabase(url, FIXTURE_DATABASE), user, password));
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

    private static void runSchemaScript(DriverManagerDataSource base) {
        String script;
        try {
            script = Files.readString(schemaScript(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读不了建表脚本：" + schemaScript(), e);
        }
        try (Connection connection = base.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS `" + FIXTURE_DATABASE
                    + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
            statement.execute("USE `" + FIXTURE_DATABASE + "`");
            for (String raw : script.split(";")) {
                String trimmed = stripComments(raw);
                if (trimmed.isEmpty()
                        || trimmed.toUpperCase(java.util.Locale.ROOT).startsWith("USE ")) {
                    continue;
                }
                statement.execute(trimmed);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("建夹具库失败（检查账号是否有 CREATE 权限）", e);
        }
    }

    /** 建表脚本路径：用例可能从 {@code gm/} 或 {@code game-platform/} 跑，两种都要能找到。 */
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
