package com.zyd.game.gameserver.config.tables;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
import java.util.List;
import java.util.Properties;

import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.config.runtime.ConfigManifest;
import com.zyd.game.config.runtime.ConfigTableException;
import com.zyd.game.config.runtime.ConfigTablesLoader;
import com.zyd.game.config.runtime.SnapshotPublisher;
import com.zyd.game.config.runtime.SnapshotZip;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.configsnapshot.ConfigSnapshotStore;
import com.zyd.game.misc.configsnapshot.JdbcConfigSnapshotStore;

/**
 * <b>真库端到端</b>：GM 上传的产物进 {@code config_snapshot} → 游戏服按「生效」或「指定
 * {@code snapshotId}」拉回来 → 解包 → 装载真实产物（{@code common_conf/server}）。
 *
 * <h2>它补的是三处假实现之间那道缝</h2>
 * 分开看三处都有用例：{@code JdbcConfigSnapshotStore} 有真库用例、
 * {@code ConfigTablesLoader} 有用例、{@code JdbcConfigSnapshotSource} 有假 store 用例。
 * 但<b>接在一起</b>还会失败的地方恰恰是「缝」：
 * <ul>
 *   <li>{@code SnapshotZip.pack} 写进 LONGBLOB 再读回来是否逐字节相同（编码/截断）；</li>
 *   <li>解包目录是否与产物目录<b>等价</b>（装载器按清单哈希校验，多一个字节都不行）；</li>
 *   <li>按 {@code snapshotId} 拉取时，拿到的是<b>那一份</b>而不是「当前生效那份」
 *       —— 热更 {@code reload.config tablesSnapshotId=...} 的全部意义就在这里。</li>
 * </ul>
 *
 * <h2>夹具为什么在本模块另写一份</h2>
 * {@code misc} 的 {@code PlatformConfigFixture} 在测试源码树里，而本仓库没有
 * {@code test-jar} 产物，{@code mainserver} 拿不到它。同样的做法在
 * {@code ItemStoreTestDatabase} 已有先例：各模块自备几十行「建库 + 跑建表脚本」，
 * <b>共用的是建表脚本本身</b>（唯一的结构来源），而不是夹具代码 ——
 * 脚本一改，两边的真库用例会同时红，这才是要守住的东西。
 *
 * <h2>缺省跳过</h2>
 * 需要 {@code -Dplatform.db.properties=<仓库外 properties>}（含 url/user/password，
 * 驱动由本模块 {@code mariadb-java-client} 运行时依赖提供）；没给就整类跳过。
 */
public class ConfigSnapshotDbEndToEndTest {

    private static final String PROPERTY = "platform.db.properties";

    private static final String SCHEMA_SCRIPT = "11-platform_config.schema.sql";

    /** 测试库：与生产库 {@code platform_config} 分开。 */
    private static final String FIXTURE_DATABASE = "platform_test_configsnapshot_e2e";

    private static final String ENV = "dev";

    /** 2026-12-08 10:00 +08:00（固定值：断言里要能认出是哪一次上传）。 */
    private static final long NOW = 1796695200000L;

    /** 真实产物的行数（与 {@code common_conf/server} 对齐；改了数据表就要改这两个数）。 */
    private static final int CURRENCY_ROWS = 188;

    private static final int STUFF_ROWS = 15;

    private static Jdbc jdbc;

    private static Path productDir;

    private static Path cacheRoot;

    @BeforeClass
    public static void openDatabase() throws IOException {
        jdbc = openFixtureDatabase();
        productDir = resolveProductDir();
        cacheRoot = Path.of("target", "e2e-config-snapshot-cache").toAbsolutePath().normalize();
    }

    @Before
    public void cleanTables() {
        jdbc.update("DELETE FROM config_snapshot");
        SnapshotPublisher.deleteRecursively(cacheRoot);
    }

    @AfterClass
    public static void cleanUp() {
        // 缓存目录是解包产物，占几百 KB：留着会让下一次运行误读「上一轮解出来的目录」。
        SnapshotPublisher.deleteRecursively(cacheRoot);
    }

    private static ConfigSnapshotStore store() {
        return new JdbcConfigSnapshotStore(jdbc);
    }

    private static String upload(Path dir, String reason) throws IOException {
        String snapshotId = ConfigManifest.snapshotId(dir);
        store().save(ENV, snapshotId, SnapshotZip.pack(dir), "gm", reason, NOW);
        return snapshotId;
    }

    @Test
    public void uploadedProductIsFetchedAndLoadedFromDatabase() throws IOException {
        String uploaded = upload(productDir, "端到端");
        assertTrue("上传必须显式切生效（上传 ≠ 生效）", store().activate(ENV, uploaded));

        JdbcConfigSnapshotSource source = new JdbcConfigSnapshotSource(store(), ENV, cacheRoot);
        Path materialized = source.materialize();

        assertEquals("游戏服日志里的 snapshot= 与库里的 SnapshotId 必须是同一个值",
                uploaded, source.snapshotId());

        // 解包结果必须与产物目录逐字节一致：装载器按清单哈希校验，差一个字节就说明
        // zip 往返或落盘环节改了内容（平台默认字符集会让「看起来一样」的文本差在字节上）。
        assertArrayEquals(Files.readAllBytes(productDir.resolve(ConfigManifest.FILE_NAME)),
                Files.readAllBytes(materialized.resolve(ConfigManifest.FILE_NAME)));
        assertArrayEquals(Files.readAllBytes(productDir.resolve("item_tbcurrency.json")),
                Files.readAllBytes(materialized.resolve("item_tbcurrency.json")));

        ConfigTablesLoader.LoadedConfig loaded =
                ConfigTablesLoader.load(materialized, List.of("currency", "stuff"));

        assertEquals("装载结果里的快照标识要与库里那一行一致", uploaded, loaded.snapshotId());
        assertEquals(CURRENCY_ROWS, loaded.tables().getTbCurrency().getDataList().size());
        assertEquals(STUFF_ROWS, loaded.tables().getTbStuff().getDataList().size());
    }

    @Test
    public void snapshotContentSurvivesBlobRoundTrip() throws IOException {
        String uploaded = upload(productDir, "字节往返");

        byte[] stored = store().bySnapshotId(ENV, uploaded).orElseThrow().content();

        assertArrayEquals("LONGBLOB 必须原样读回（zip 是二进制，任何转码都会让哈希对不上）",
                SnapshotZip.pack(productDir), stored);
    }

    @Test
    public void hotReloadByIdFetchesThatSnapshotNotTheActiveOne() throws IOException {
        String full = upload(productDir, "完整版");

        // 第二份：只有 stuff 表（清单按实际文件重新生成，所以它是「另一份合法产物」）。
        // 用它来证明「按 id 取」取的是指定的那一份，而不是当前生效那一份。
        Path partial = Files.createTempDirectory("cfg-partial-");
        try {
            List<ConfigManifest.Entry> entries = new ArrayList<>();
            for (ConfigManifest.Entry entry : ConfigManifest.read(productDir)) {
                if (entry.table().equals("stuff")) {
                    entries.add(entry);
                }
            }
            Files.copy(productDir.resolve("item_tbstuff.json"), partial.resolve("item_tbstuff.json"));
            ConfigManifest.write(partial, entries);
            String incomplete = upload(partial, "只有 stuff");
            assertTrue(store().activate(ENV, incomplete));

            JdbcConfigSnapshotSource source = new JdbcConfigSnapshotSource(store(), ENV, cacheRoot);

            // 当前生效是 incomplete，但按 id 拉 full 必须拿到 full。
            Path materialized = source.materialize(full);
            ConfigTablesLoader.LoadedConfig loaded =
                    ConfigTablesLoader.load(materialized, List.of("currency", "stuff"));
            assertEquals("按 id 拉取拿到的必须是那一份，不能回落到当前生效版本",
                    full, loaded.snapshotId());
            assertEquals(CURRENCY_ROWS, loaded.tables().getTbCurrency().getDataList().size());

            // 反向：拉 incomplete 这份，缺 currency 必须<b>抛</b>，而不是给张空表。
            Path incompleteDir = source.materialize(incomplete);
            try {
                ConfigTablesLoader.load(incompleteDir, List.of("currency"));
                fail("缺本进程需要的表必须失败：给出空表会让所有物品「悄悄不存在」");
            } catch (ConfigTableException expected) {
                assertTrue("报错要指名缺哪张表：" + expected.getMessage(),
                        expected.getMessage().contains("currency"));
            }
        } finally {
            SnapshotPublisher.deleteRecursively(partial);
        }
    }

    @Test
    public void activatingUnknownSnapshotIsRejectedBeforeAnyFetch() throws IOException {
        upload(productDir, "v1");
        String unknown = "0123456789abcdef".repeat(4);

        assertTrue("没有生效版本时游戏服必须报错，而不是拿一份空配置启动",
                store().active(ENV).isEmpty());

        JdbcConfigSnapshotSource source = new JdbcConfigSnapshotSource(store(), ENV, cacheRoot);
        try {
            source.materialize();
            fail("没有生效快照时 materialize() 必须抛");
        } catch (IllegalStateException expected) {
            assertTrue("报错要指名环境与补救方式：" + expected.getMessage(),
                    expected.getMessage().contains(ENV)
                            && expected.getMessage().contains(ConfigTablesInitial.CONFIG_SOURCE_PROPERTY));
        }

        assertFalse("未知快照不该被激活", store().activate(ENV, unknown));
        assertTrue(store().active(ENV).isEmpty());
    }

    // ================= 夹具（本模块自备，见类注释） =================

    private static Jdbc openFixtureDatabase() {
        String path = System.getProperty(PROPERTY);
        Assume.assumeTrue("未提供 -D" + PROPERTY + "，跳过真实库用例",
                path != null && !path.isBlank());
        Assume.assumeTrue("properties 文件不存在：" + path, Files.isRegularFile(Path.of(path)));
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            properties.load(in);
        } catch (IOException e) {
            Assume.assumeNoException("读不了 properties：" + path, e);
        }
        String url = properties.getProperty("url");
        String user = properties.getProperty("user");
        String password = properties.getProperty("password");
        assumeDriverPresent(properties);
        DriverManagerDataSource base = new DriverManagerDataSource(url, user, password);
        runSchemaScript(base);
        return new Jdbc(new DriverManagerDataSource(withDatabase(url, FIXTURE_DATABASE), user, password));
    }

    private static void assumeDriverPresent(Properties properties) {
        String driver = properties.getProperty("driver", "");
        if (driver.isBlank()) {
            return;
        }
        try {
            Class.forName(driver);
        } catch (ClassNotFoundException e) {
            Assume.assumeNoException("JDBC 驱动不在 classpath：" + driver, e);
        }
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

    /** 建测试库并执行建表脚本（幂等）。脚本里的 {@code USE} 跳过，目标库由连接决定。 */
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

    /**
     * 建表脚本的路径：用例既可能从 {@code mainserver/} 跑（Maven），也可能从
     * {@code game-platform/} 跑（IDE）。只认一种的结果是另一种下整类被静默跳过，看起来像全绿。
     */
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

    /** 真实产物目录 {@code game-platform/common_conf/server}（服务端那一份，不含客户端行）。 */
    private static Path resolveProductDir() {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> candidates = List.of(
                cwd.resolve("common_conf").resolve("server"),
                cwd.resolve("..").resolve("common_conf").resolve("server"));
        for (Path candidate : candidates) {
            Path normalized = candidate.normalize();
            if (Files.isRegularFile(normalized.resolve(ConfigManifest.FILE_NAME))) {
                return normalized;
            }
        }
        throw new IllegalStateException("找不到配置产物目录 common_conf/server，试过：" + candidates);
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
