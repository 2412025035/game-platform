package com.zyd.game.misc.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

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
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

/**
 * {@link JdbcItemStore} 的 SQL 形状：<b>累加不是覆盖、扣减不会变负、类型之间互不影响</b>。
 *
 * <h2>为什么必须用真实库</h2>
 * 这些缺陷都不会编译失败，只会让数据「看起来对、实际不对」：
 * <ul>
 *   <li>{@code ON DUPLICATE KEY UPDATE Amount = VALUES(Amount)}（写成覆盖）——
 *       假存储测不出来，真库上表现为「越领取越少」；</li>
 *   <li>扣减漏了 {@code AND Amount >= ?} —— 数量会变成负数，之后所有上限判断都失效；</li>
 *   <li>主键里漏了 {@code ItemType} —— 同 id 的货币与道具互相覆盖。</li>
 * </ul>
 *
 * <h2>为什么用真实建表脚本</h2>
 * 与 {@code JdbcGameplayConfigStoreTest} 同一口径：夹具直接用 {@code db/12-platform-item.sql}，
 * 脚本改了而用例没跟上会立刻红；另写一份夹具则会出现「夹具是新的、线上脚本是旧的」。
 * 用例只在自己建的夹具库里增删，不碰 {@code platform_item}。
 *
 * <h2>为什么缺省跳过</h2>
 * 本模块不声明 JDBC 驱动（GPL-2.0 的 MySQL Connector/J 与本工程许可不兼容）。用
 * {@code -Dplatform.db.properties=<仓库外的 properties> -Preal-db-tests} 显式开启；
 * 缺省 {@code Assume} 跳过，否则没装库的机器上 {@code mvn -o install} 会红。
 */
public class JdbcItemStoreTest {

    private static final String PROPERTY = "platform.db.properties";

    /** 夹具库：与生产库 {@code platform_item} 分开。 */
    private static final String FIXTURE_DATABASE = "platform_test_item";

    /** 建表脚本（唯一的结构来源）。 */
    private static final String SCHEMA_SCRIPT = "12-platform-item.sql";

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
    public void cleanTable() {
        jdbc.update("DELETE FROM user_item");
    }

    @Test
    public void addInsertsThenAccumulates() {
        JdbcItemStore store = new JdbcItemStore(jdbc);

        store.add(1L, ItemType.CURRENCY, 1, 100L);
        store.add(1L, ItemType.CURRENCY, 1, 50L);

        assertEquals("第二次必须是累加（写成覆盖会得到 50）", 150L,
                store.read(1L, ItemType.CURRENCY).get(1).longValue());
    }

    @Test
    public void subtractReducesAmount() {
        JdbcItemStore store = new JdbcItemStore(jdbc);
        store.add(1L, ItemType.CURRENCY, 1, 100L);

        assertTrue(store.subtract(1L, ItemType.CURRENCY, 1, 30L));

        assertEquals(70L, store.read(1L, ItemType.CURRENCY).get(1).longValue());
    }

    @Test
    public void subtractRejectsWhenNotEnoughAndLeavesAmountUntouched() {
        JdbcItemStore store = new JdbcItemStore(jdbc);
        store.add(1L, ItemType.CURRENCY, 1, 10L);

        assertFalse("不足要返回 false", store.subtract(1L, ItemType.CURRENCY, 1, 11L));

        assertEquals("不足时不能把数量扣成负数（那会让之后所有上限判断失效）", 10L,
                store.read(1L, ItemType.CURRENCY).get(1).longValue());
    }

    @Test
    public void subtractOnMissingRowIsFalse() {
        JdbcItemStore store = new JdbcItemStore(jdbc);

        assertFalse(store.subtract(404L, ItemType.PROP, 1, 1L));
        assertTrue(store.read(404L, ItemType.PROP).isEmpty());
    }

    @Test
    public void typesAreIsolated() {
        JdbcItemStore store = new JdbcItemStore(jdbc);

        store.add(1L, ItemType.CURRENCY, 7, 100L);
        store.add(1L, ItemType.PROP, 7, 3L);

        Map<Integer, Long> currency = store.read(1L, ItemType.CURRENCY);
        Map<Integer, Long> prop = store.read(1L, ItemType.PROP);
        assertEquals("同 id 不同种类必须互不影响（主键漏了 ItemType 会互相覆盖）",
                100L, currency.get(7).longValue());
        assertEquals(3L, prop.get(7).longValue());
    }

    @Test
    public void usersAreIsolated() {
        JdbcItemStore store = new JdbcItemStore(jdbc);

        store.add(1L, ItemType.CURRENCY, 1, 10L);
        store.add(2L, ItemType.CURRENCY, 1, 20L);

        assertEquals(10L, store.read(1L, ItemType.CURRENCY).get(1).longValue());
        assertEquals(20L, store.read(2L, ItemType.CURRENCY).get(1).longValue());
    }

    @Test
    public void concurrentAddsDoNotLoseUpdates() throws Exception {
        JdbcItemStore store = new JdbcItemStore(jdbc);
        int threads = 8;
        int perThread = 50;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int j = 0; j < perThread; j++) {
                        store.add(9L, ItemType.CURRENCY, 1, 1L);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals("并发累加不能丢更新（读改写会丢，单条 SQL 不会）",
                (long) threads * perThread, store.read(9L, ItemType.CURRENCY).get(1).longValue());
    }

    // ---------------------------------------------------------------- 夹具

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
            throw new IllegalStateException("<JdbcItemStoreTest> properties 里没有 url");
        }
        int slash = url.lastIndexOf('/');
        int query = url.indexOf('?', slash);
        String suffix = query < 0 ? "" : url.substring(query);
        return url.substring(0, slash + 1) + database + suffix;
    }

    /** 建夹具库并执行建表脚本（{@code USE} 一律跳过，改由连接自身切换），幂等。 */
    private static void ensureFixtureSchema(DataSource dataSource) {
        List<String> statements = new ArrayList<>();
        for (String statement : stripComments(readSchemaScript()).split(";")) {
            String trimmed = statement.trim();
            if (trimmed.isEmpty() || trimmed.toUpperCase(java.util.Locale.ROOT).startsWith("USE ")) {
                continue;
            }
            statements.add(trimmed);
        }
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS `" + FIXTURE_DATABASE
                    + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
            // 必须先切库：脚本里的 USE 被跳过了，否则表会建到 properties 里那个库上，
            // 而症状是「建库成功了、测试全红：表不存在」。
            statement.execute("USE `" + FIXTURE_DATABASE + "`");
            for (String sql : statements) {
                statement.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("建夹具库失败（检查 properties 指向的账号是否有 CREATE 权限）", e);
        }
    }

    private static String readSchemaScript() {
        try {
            return Files.readString(schemaScript(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读不了建表脚本：" + schemaScript(), e);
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
