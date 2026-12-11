package com.zyd.game.gm.configtable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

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
 * <b>GM 上传真库端到端</b>：{@code GmConfigTableService.store(...)} 写库 → {@code activate(...)}
 * 切生效指针 → <b>把库里那一行取回来，确认真能装载</b>。
 *
 * <h2>为什么这条不能只靠假 store</h2>
 * 假 store 只能证明「收到了一次 save 调用」。这条链上有三件事只有真库能回答：
 * <ul>
 *   <li>{@code Content} 是 {@code LONGBLOB}，zip 是二进制 —— 落库被当文本转码就悄悄坏了，
 *       而 save 不会报错；</li>
 *   <li>{@code SnapshotId} 是 {@code CHAR(64)}，与清单哈希长度一致；截断/补空格都会让
 *       游戏服按 id 取不到（报「没有快照」，看起来像没上传成功）；</li>
 *   <li>「上传成功但库里没有」这种半可用状态，只能靠读回同一行来排除。</li>
 * </ul>
 *
 * <h2>开启方式</h2>
 * {@code -Dplatform.db.properties=<仓库外 properties>}（键 {@code url / user / password / driver}）。
 * 该 properties 指向的运行实例需要 {@code CREATE DATABASE} 权限 —— 用例自建
 * {@code platform_test_gm_configtable} 库并执行 {@code db/schema/11-platform_config.schema.sql}，
 * <b>不会碰生产库</b>。缺省时整类跳过（没装库的机器上 {@code mvn install} 不该红）。
 */
class GmConfigTableSnapshotDbTest {

    private static final String PROPERTY = "platform.db.properties";

    private static final String SCHEMA_SCRIPT = "11-platform_config.schema.sql";

    private static final String FIXTURE_DATABASE = "platform_test_gm_configtable";

    private static final String ENV = "dev";

    private static final int CURRENCY_ROWS = 188;

    private static final int STUFF_ROWS = 15;

    private static Jdbc jdbc;

    private static Path productDir;

    private static Path uploadDir;

    private static GmConfigTableService service;

    @BeforeAll
    static void openDatabase() throws IOException {
        jdbc = openFixtureDatabase();
        productDir = resolveProductDir();
        uploadDir = Files.createTempDirectory("gm-config-tables-");
        ConfigSnapshotStore store = new JdbcConfigSnapshotStore(jdbc);
        service = new GmConfigTableService(uploadDir.toString(), 10L * 1024 * 1024, store, ENV);
    }

    @AfterAll
    static void cleanUp() {
        if (uploadDir != null) {
            SnapshotPublisher.deleteRecursively(uploadDir);
        }
    }

    @BeforeEach
    void cleanTables() {
        jdbc.update("DELETE FROM config_snapshot");
        SnapshotPublisher.deleteRecursively(uploadDir);
    }

    private static OptionalLong isActive(String snapshotId) {
        return jdbc.queryLong(
                "SELECT IsActive FROM config_snapshot WHERE Env = ? AND SnapshotId = ?", ENV, snapshotId);
    }

    private static OptionalLong rowCount() {
        return jdbc.queryLong("SELECT COUNT(*) FROM config_snapshot");
    }

    private GmConfigTableView uploadProductZip(String label) throws IOException {
        return service.store(label, "gm-tester",
                List.of(new GmConfigTableService.UploadedFile("product.zip", SnapshotZip.pack(productDir))));
    }

    @Test
    void uploadWritesRowAndActivateSwitchesPointer() throws IOException {
        String expectedId = ConfigManifest.snapshotId(productDir);

        GmConfigTableView view = uploadProductZip("端到端");

        assertEquals(expectedId, view.fullSnapshotId(),
                "页面展示的哈希必须是清单哈希（与游戏服日志 snapshot= 同值）");
        assertEquals(1L, rowCount().orElseThrow());
        assertEquals(0L, isActive(expectedId).orElseThrow(), "上传不等于生效");

        assertTrue(service.activate(expectedId));
        assertEquals(1L, isActive(expectedId).orElseThrow());
    }

    @Test
    void databaseContentIsLoadableByTheGameServer() throws IOException {
        GmConfigTableView view = uploadProductZip("可从库装载");
        assertTrue(service.activate(view.fullSnapshotId()));

        // 站在游戏服的位置：只从库里读，不碰 GM 的磁盘目录。
        byte[] stored = store().bySnapshotId(ENV, view.fullSnapshotId()).orElseThrow().content();
        Path unpacked = Files.createTempDirectory("gm-db-unpack-");
        try {
            SnapshotZip.unpack(stored, unpacked);
            ConfigTablesLoader.LoadedConfig loaded =
                    ConfigTablesLoader.load(unpacked, List.of("currency", "stuff"));

            assertEquals(view.fullSnapshotId(), loaded.snapshotId(),
                    "GM 写进库的那一份必须与 GM 校验过的清单是同一个标识");
            assertEquals(CURRENCY_ROWS, loaded.tables().getTbCurrency().getDataList().size());
            assertEquals(STUFF_ROWS, loaded.tables().getTbStuff().getDataList().size());
        } finally {
            SnapshotPublisher.deleteRecursively(unpacked);
        }
    }

    @Test
    void auditFieldsAreWritten() throws IOException {
        GmConfigTableView view = uploadProductZip("工单 A-1");

        String operator = jdbc.queryString(
                "SELECT Operator FROM config_snapshot WHERE Env = ? AND SnapshotId = ?",
                ENV, view.fullSnapshotId()).orElseThrow();
        String reason = jdbc.queryString(
                "SELECT Reason FROM config_snapshot WHERE Env = ? AND SnapshotId = ?",
                ENV, view.fullSnapshotId()).orElseThrow();

        assertEquals("gm-tester", operator, "上传者必须落库（审计要能回答谁传的）");
        assertEquals("工单 A-1", reason, "工单号必须落库");
    }

    @Test
    void listShowsUploadedSnapshot() throws IOException {
        GmConfigTableView view = uploadProductZip("列表");

        List<GmConfigTableView> listed = service.list();

        assertEquals(1, listed.size());
        assertEquals(view.fullSnapshotId(), listed.get(0).fullSnapshotId());
        assertEquals(2, listed.get(0).tables().size());
    }

    @Test
    void brokenSnapshotIsRejectedAndNothingIsWritten() throws IOException {
        // 改掉一个字节、不动清单：这正是「手工改过产物里的某个值」在生产上的样子。
        byte[] tampered = tamperZip(SnapshotZip.pack(productDir));

        assertThrows(ConfigTableException.class,
                () -> service.store("坏包", "gm-tester",
                        List.of(new GmConfigTableService.UploadedFile("product.zip", tampered))));

        assertEquals(0L, rowCount().orElseThrow(), "校验不过的包不许留下任何行");
        try (var children = Files.list(uploadDir)) {
            assertFalse(children.findAny().isPresent(), "失败的上传不该留下目录");
        }
    }

    private static ConfigSnapshotStore store() {
        return new JdbcConfigSnapshotStore(jdbc);
    }

    /** 重写 zip，把某个数据文件的最后一个字节改掉（清单里的哈希就不再匹配）。 */
    private static byte[] tamperZip(byte[] zip) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (InputStream in = new java.io.ByteArrayInputStream(zip);
             java.util.zip.ZipInputStream source = new java.util.zip.ZipInputStream(in);
             ZipOutputStream out = new ZipOutputStream(bytes)) {
            ZipEntry entry;
            boolean tampered = false;
            while ((entry = source.getNextEntry()) != null) {
                byte[] content = source.readAllBytes();
                if (!tampered && entry.getName().endsWith(".json")
                        && !entry.getName().equals(ConfigManifest.FILE_NAME)) {
                    content[content.length - 1] ^= 0x01;
                    tampered = true;
                }
                ZipEntry copy = new ZipEntry(entry.getName());
                copy.setTime(0L);
                out.putNextEntry(copy);
                out.write(content);
                out.closeEntry();
            }
            Assumptions.assumeTrue(tampered, "测试 zip 里没有可篡改的数据文件");
        }
        return bytes.toByteArray();
    }

    // ================= 夹具 =================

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

    /** 真实产物目录 {@code game-platform/common_conf/server}。 */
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
