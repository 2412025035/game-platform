package com.zyd.game.gameserver.objectstorage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.misc.objectstorage.JdbcObjectStorage;
import com.zyd.game.jdbc.Jdbc;

/**
 * {@link JdbcObjectStorage} 的<b>真实库</b>守卫：建表 → 写 → 读 → 过期 → 删，全部走真 SQL。
 *
 * <h2>为什么必须有这一层</h2>
 * SQL 拼错不会在编译期暴露，而这里的失败方式尤其隐蔽：{@code Key} 的排序规则写错会让
 * 「{@code Gold} 与 {@code gold} 串成一行」，过期判断写反会让「该过期的读得到」。
 * 只测序列化（{@link ObjectSerializerTest}）根本碰不到这些问题。
 *
 * <h2>为什么这条用例在 {@code mainserver} 而不在 {@code misc}</h2>
 * 被测类 {@link JdbcObjectStorage} 在 {@code misc}（公共层，谁都能用），但 {@code misc}
 * 的测试 classpath <b>刻意没有 JDBC 驱动</b>（{@code MiscClasspathIsolationTest} 守着这条）。
 * 没有驱动就只能看到 {@code No suitable driver found}，那验证不了任何 SQL。
 * 所以「类在 misc、真实库验证在 mainserver」—— 后者本来就有驱动（部署方自备那个）。
 *
 * <h2>怎么跑（缺省跳过）</h2>
 * 与仓库里其它真实库用例同一约定：{@code -Dplatform.db.properties=<仓库外的 properties>}，
 * 文件里至少要有 {@code url} / {@code user} / {@code password}。驱动由部署方提供
 * （本工程默认带 MariaDB Connector/J）。用例自建表 {@code OS_TestObjectStorage} 并在结束时删掉。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code SELECT} 里的 {@code ExpireDatetime <= NOW()} 改成 {@code >=} →
 * {@link #expiredValueIsNotReadable()} 红；把 {@code Key} 的 {@code utf8_bin} 去掉 →
 * {@link #keyIsCaseSensitive()} 红。
 */
public class JdbcObjectStorageTest {

    private static final String PROPERTY = "platform.db.properties";

    private static final String TABLE = "OS_TestObjectStorage";

    private static final long ID = 987654321L;

    private static JdbcObjectStorage storage;

    private static Jdbc jdbc;

    @BeforeClass
    public static void setUp() {
        String path = System.getProperty(PROPERTY);
        Assume.assumeTrue("未提供 -D" + PROPERTY + "，跳过真实库用例", path != null && !path.isBlank());
        Assume.assumeTrue("properties 文件不存在：" + path, Files.isRegularFile(Path.of(path)));
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            props.load(in);
        } catch (Exception e) {
            throw new IllegalStateException("读取 " + path + " 失败", e);
        }
        String url = props.getProperty("url");
        if (url.startsWith("jdbc:mysql:") && !url.contains("permitMysqlScheme")) {
            url = url + (url.contains("?") ? "&" : "?") + "permitMysqlScheme=true";
        }
        // 低频工具路径：每次新建连接即可（游戏服的高频路径应该给连接池）
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url,
                props.getProperty("user"), props.getProperty("password"));
        jdbc = new Jdbc(dataSource);
        storage = new JdbcObjectStorage("test", dataSource, TABLE, "Id");
        storage.createTableIfNotExists();
    }

    @AfterClass
    public static void tearDown() {
        if (jdbc != null) {
            // 用例自己建的表自己删：留着会让下次运行的断言受「上一轮残留」影响
            try {
                jdbc.update("DROP TABLE IF EXISTS `" + TABLE + "`");
            } catch (Throwable ignore) {
                // 清理失败不该让用例变红（它不影响判据）
            }
        }
    }

    @Test
    public void writesAndReadsBack() {
        storage.setObject(ID, "roundTrip", "hello");
        assertEquals("hello", storage.getObject(ID, "roundTrip"));
    }

    @Test
    public void missingKeyIsNull() {
        assertNull("没存过的 key 必须是 null", storage.getObject(ID, "never-written"));
    }

    @Test
    public void keyIsCaseSensitive() {
        storage.setObject(ID, "Gold", 1);
        storage.setObject(ID, "gold", 2);
        assertEquals("Key 用 utf8_bin：大小写是两个不同的 key", 1, storage.getObject(ID, "Gold"));
        assertEquals("Key 用 utf8_bin：大小写是两个不同的 key", 2, storage.getObject(ID, "gold"));
    }

    @Test
    public void setIfNotExistsOnlyWritesOnce() {
        assertTrue("第一次必须写进去", storage.setObjectIfNotExists(ID, "once", "first", 600));
        assertFalse("第二次必须返回 false 且不改值", storage.setObjectIfNotExists(ID, "once", "second", 600));
        assertEquals("first", storage.getObject(ID, "once"));
    }

    @Test
    public void expiredValueIsNotReadable() {
        storage.setObjectAndExpireInSecond(ID, "expiring", "gone", 1);
        assertEquals("刚写进去要读得到", "gone", storage.getObject(ID, "expiring"));
        sleepQuietly(2100);
        assertNull("过期之后必须读不到（ExpireDatetime <= NOW() 视为不存在）",
                storage.getObject(ID, "expiring"));
    }

    @Test
    public void batchReadAndDelete() {
        Map<String, Object> batch = new LinkedHashMap<String, Object>();
        batch.put("a", "A");
        batch.put("b", "B");
        batch.put("c", "C");
        storage.setObjects(ID, batch);

        Map<String, Object> read = storage.getObjectMap(ID, Arrays.asList("a", "b", "missing"));
        assertEquals("只返回存在的 key", 2, read.size());
        assertEquals("A", read.get("a"));
        assertEquals("B", read.get("b"));

        assertTrue("删掉存在的 key 必须返回 true", storage.deleteObject(ID, "a"));
        assertNull("删掉之后读不到", storage.getObject(ID, "a"));
        assertFalse("删不存在的 key 返回 false", storage.deleteObject(ID, "never-written"));
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
