package com.zyd.game.misc.gameplayconfig;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import javax.sql.DataSource;

import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

/**
 * <b>真实数据库上的发布与读取契约</b>：验证 {@code db/11-platform-config.sql} 的两张表
 * 与 {@link JdbcGameplayConfigPublisher} / {@link JdbcGameplayConfigStore} 的 SQL 真的对得上。
 *
 * <h2>它补的是纯逻辑用例补不到的那一段</h2>
 * {@code GameplayConfigDigestDiffTest} 只证明「摘要与差异算得对」。列名写错、主键少一列、
 * {@code ON DUPLICATE KEY UPDATE} 没生效这些都不会编译失败，只会让发布「看起来成功但读不到」。
 *
 * <h2>为什么用真实建表脚本而不是另写一份夹具</h2>
 * 这两张表是 <b>platform 自己的</b>（不是借来的），所以夹具直接用 {@code db/11-platform-config.sql}：
 * 脚本里加一列而用例没跟上时，这里会立刻红 —— 另写一份夹具则会出现「夹具是新的、线上脚本是旧的」
 * 这种最难查的漂移。脚本里的 {@code USE platform_config} 会被替换成夹具库，
 * 用例<b>不会</b>碰生产库。
 *
 * <h2>为什么缺省跳过</h2>
 * 本模块不声明 JDBC 驱动（MySQL Connector/J 是 GPL-2.0，与本工程许可不兼容），
 * 驱动由部署方提供。所以这组用例用 {@code -Dplatform.db.properties=<仓库外的 properties>}
 * 显式开启；缺省 {@code Assume} 跳过，否则没装库的机器上 {@code mvn -o install} 会红。
 */
public class JdbcGameplayConfigStoreTest {

    private static final String PROPERTY = "platform.db.properties";

    /** 夹具库名：与生产库 {@code platform_config} 分开，用例只在自己建的库里增删行。 */
    private static final String FIXTURE_DATABASE = "platform_test_gameplayconfig";

    /** 建表脚本：与 {@code platform/db/} 下的文件保持一致（这是唯一的结构来源）。 */
    private static final String SCHEMA_SCRIPT = "11-platform-config.sql";

    private static Jdbc jdbc;

    @BeforeClass
    public static void openDatabase() {
        Properties properties = loadProperties();
        String url = properties.getProperty("url");
        String user = properties.getProperty("user");
        String password = properties.getProperty("password");
        ensureFixtureSchema(new DriverManagerDataSource(url, user, password));
        DataSource dataSource = new DriverManagerDataSource(withDatabase(url, FIXTURE_DATABASE), user, password);
        jdbc = new Jdbc(dataSource);
    }

    @Before
    public void cleanTables() {
        jdbc.update("DELETE FROM gameplay_config");
        jdbc.update("DELETE FROM gameplay_config_version");
    }

    @Test
    public void firstPublishAllocatesVersionOneAndIsReadable() {
        JdbcGameplayConfigPublisher publisher = new JdbcGameplayConfigPublisher(jdbc);
        Map<String, String> entries = new LinkedHashMap<String, String>();
        entries.put("reward.daily", "100");
        entries.put("reward.weekly", "700");

        GameplayConfigPublishResult result = publisher.publish("reward", entries, "gm-001", "首版");
        assertTrue("首次发布要真的写", result.published());
        assertEquals("首次发布前没有版本", 0L, result.previousVersion());
        assertEquals("首次发布从 1 开始", 1L, result.version());
        assertEquals("条目数", 2, result.rowCount());
        assertEquals("首次发布全是新增", 2, result.diff().added());

        JdbcGameplayConfigStore store = new JdbcGameplayConfigStore(jdbc);
        GameplayConfigVersion version = store.version("reward").orElse(null);
        assertNotNull("发布后要能读到版本行", version);
        assertEquals(1L, version.version());
        assertEquals("摘要与返回值一致", result.digest(), version.digest());
        assertEquals("RowCount 要落库", 2, version.rowCount());
        assertEquals("Operator 要落库", "gm-001", version.operator());
        assertTrue("PublishedAtMs 要落库", version.publishedAtMs() > 0);
        assertTrue("DiffSummary 要落库：" + version.diffSummary(),
                version.diffSummary().startsWith("+2 -0 ~0"));

        Map<String, String> content = store.currentContent("reward");
        assertEquals("按当前版本读到两条", 2, content.size());
        assertEquals("100", content.get("reward.daily"));
        assertEquals("700", content.get("reward.weekly"));
    }

    @Test
    public void republishBumpsVersionAndKeepsOldRows() {
        JdbcGameplayConfigPublisher publisher = new JdbcGameplayConfigPublisher(jdbc);
        JdbcGameplayConfigStore store = new JdbcGameplayConfigStore(jdbc);
        publisher.publish("reward", Map.of("a", "1", "b", "2"), "gm-001", "");

        Map<String, String> second = new LinkedHashMap<String, String>();
        second.put("a", "1");
        second.put("b", "9");
        second.put("c", "3");
        GameplayConfigPublishResult result = publisher.publish("reward", second, "gm-002", "");

        assertEquals("版本号由存储 +1", 2L, result.version());
        assertEquals(1L, result.previousVersion());
        assertEquals("修改 1 条", 1, result.diff().changed());
        assertEquals("新增 1 条", 1, result.diff().added());
        assertEquals("删除 0 条", 0, result.diff().removed());

        assertEquals("旧版本的行必须还在（客户端可能还在用旧版本）",
                Map.of("a", "1", "b", "2"), store.content("reward", 1L));
        assertEquals("新版本读到新内容", Map.of("a", "1", "b", "9", "c", "3"), store.content("reward", 2L));
        assertEquals("当前版本指向 2", 2L, store.version("reward").orElseThrow().version());
    }

    @Test
    public void republishingSameContentDoesNotBumpVersion() {
        JdbcGameplayConfigPublisher publisher = new JdbcGameplayConfigPublisher(jdbc);
        JdbcGameplayConfigStore store = new JdbcGameplayConfigStore(jdbc);
        Map<String, String> entries = Map.of("a", "1");
        publisher.publish("reward", entries, "gm-001", "");

        GameplayConfigPublishResult second = publisher.publish("reward", entries, "gm-002", "");
        assertFalse("内容没变就不是一次发布", second.published());
        assertEquals(GameplayConfigPublishResult.Outcome.UNCHANGED, second.outcome());
        assertEquals("幂等命中不涨版本号（涨了所有客户端都要白拉一遍）",
                second.previousVersion(), second.version());
        assertEquals(1L, store.version("reward").orElseThrow().version());

        // 顺序不同的同一份内容也算「没变」：摘要按 ConfigKey 排序算，不按插入顺序。
        Map<String, String> reversed = new LinkedHashMap<String, String>();
        reversed.put("a", "1");
        assertFalse("键顺序不同不算内容变化", publisher.publish("reward", reversed, "gm-003", "").published());
    }

    @Test
    public void emptyFamilyIsRejectedWithoutTouchingTheStore() {
        JdbcGameplayConfigPublisher publisher = new JdbcGameplayConfigPublisher(jdbc);
        JdbcGameplayConfigStore store = new JdbcGameplayConfigStore(jdbc);
        publisher.publish("reward", Map.of("a", "1"), "gm-001", "");

        try {
            publisher.publish("reward", Map.of(), "gm-001", "误发的空族");
            fail("空族必须拒绝：发布一个空族等于把玩法配置清空");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息里要说清为什么：" + expected.getMessage(), expected.getMessage().contains("空族"));
        }
        assertEquals("被拒的发布不能动版本号", 1L, store.version("reward").orElseThrow().version());
        assertEquals("内容也不能变", Map.of("a", "1"), store.currentContent("reward"));
    }

    @Test
    public void invalidArgumentsNameTheOffendingItem() {
        JdbcGameplayConfigPublisher publisher = new JdbcGameplayConfigPublisher(jdbc);
        Map<String, String> withNullValue = new LinkedHashMap<String, String>();
        withNullValue.put("a", "1");
        withNullValue.put("b", null);
        assertIllegalArgument(() -> publisher.publish("  ", Map.of("a", "1"), "", ""), "配置族不能为空");
        assertIllegalArgument(() -> publisher.publish("re ward", Map.of("a", "1"), "", ""), "含空白");
        assertIllegalArgument(() -> publisher.publish("reward", Map.of(" ", "1"), "", ""), "键为空");
        assertIllegalArgument(() -> publisher.publish("reward", withNullValue, "", ""), "值为 null");
    }

    @Test
    public void unknownVersionReadsAsEmptyButFamilyStillHasAVersion() {
        JdbcGameplayConfigPublisher publisher = new JdbcGameplayConfigPublisher(jdbc);
        JdbcGameplayConfigStore store = new JdbcGameplayConfigStore(jdbc);
        publisher.publish("reward", Map.of("a", "1"), "", "");

        assertTrue("不存在的版本读成空表（合法族的内容永远非空）", store.content("reward", 99L).isEmpty());
        assertTrue("没发布过的族读成空表", store.currentContent("no_such_family").isEmpty());
        Optional<GameplayConfigVersion> missing = store.version("no_such_family");
        assertTrue("从未发布过的族没有版本行（不是 version=0 的记录）", missing.isEmpty());
        assertNull("versions() 里不该有它", store.versions().stream()
                .filter(version -> version.family().equals("no_such_family")).findAny().orElse(null));
    }

    @Test
    public void concurrentPublishOfSameFamilyGetsDistinctVersions() throws Exception {
        JdbcGameplayConfigPublisher publisher = new JdbcGameplayConfigPublisher(jdbc);
        JdbcGameplayConfigStore store = new JdbcGameplayConfigStore(jdbc);
        publisher.publish("reward", Map.of("seed", "0"), "", "");

        int publishers = 4;
        ExecutorService pool = Executors.newFixedThreadPool(publishers);
        try {
            List<Callable<GameplayConfigPublishResult>> tasks = new ArrayList<Callable<GameplayConfigPublishResult>>();
            for (int index = 0; index < publishers; index++) {
                final int slot = index;
                tasks.add(() -> publisher.publish("reward", Map.of("seed", "0", "slot", String.valueOf(slot)),
                        "gm-" + slot, ""));
            }
            List<Future<GameplayConfigPublishResult>> futures = pool.invokeAll(tasks);
            List<Long> versions = new ArrayList<Long>();
            for (Future<GameplayConfigPublishResult> future : futures) {
                GameplayConfigPublishResult result = future.get();
                assertTrue("内容各不相同，都应该是真正的发布", result.published());
                versions.add(result.version());
            }
            assertEquals("并发发布必须拿到互不相同的版本号（行锁串行化）",
                    publishers, (int) versions.stream().distinct().count());
            assertEquals("最终版本 = 1(seed) + 并发发布数", 1L + publishers,
                    store.version("reward").orElseThrow().version());
        } finally {
            pool.shutdownNow();
        }
    }

    private static void assertIllegalArgument(Runnable action, String expectedFragment) {
        try {
            action.run();
            fail("参数不合法必须抛 IllegalArgumentException（而不是写进库再让别人去猜）");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息里要指名问题项（" + expectedFragment + "）：" + expected.getMessage(),
                    expected.getMessage().contains(expectedFragment));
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

    /** 把 JDBC URL 里的库名换掉（{@code jdbc:mysql://host:port/db?params} → 换成夹具库）。 */
    private static String withDatabase(String url, String database) {
        if (url == null || url.isEmpty()) {
            throw new IllegalStateException("<JdbcGameplayConfigStoreTest> properties 里没有 url");
        }
        int slash = url.lastIndexOf('/');
        int query = url.indexOf('?', slash);
        String suffix = query < 0 ? "" : url.substring(query);
        return url.substring(0, slash + 1) + database + suffix;
    }

    /**
     * 建夹具库并执行 {@code platform/db/11-platform-config.sql} 的建表语句，幂等。
     *
     * <p>脚本里的 {@code USE} 一律跳过，改由连接自身的库（夹具库）决定目标 ——
     * 这样脚本可以继续给运维直接执行，用例也不必再维护第二份 DDL。
     */
    private static void ensureFixtureSchema(DataSource base) {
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
     * 建表脚本的路径：用例既可能从 {@code platform/} 跑（IDE、手工 java），
     * 也可能从 {@code platform/misc/} 跑（Maven 模块目录），两种都要能找到 ——
     * 只认一种的结果是另一种下整类被静默跳过，而那种现象看起来像「全绿」。
     */
    private static Path schemaScript() {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> candidates = new ArrayList<Path>();
        candidates.add(cwd.resolve("db").resolve(SCHEMA_SCRIPT));
        candidates.add(cwd.resolve("..").resolve("db").resolve(SCHEMA_SCRIPT));
        candidates.add(cwd.resolve("misc").resolve("..").resolve("db").resolve(SCHEMA_SCRIPT));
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
