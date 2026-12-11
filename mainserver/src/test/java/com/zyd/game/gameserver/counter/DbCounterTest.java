package com.zyd.game.gameserver.counter;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Properties;

import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.DbGroup;
import com.zyd.game.gameserver.db.runtime.JdbcDb;
import com.zyd.game.jdbc.DriverManagerDataSource;

/**
 * {@link DbCounter} 的<b>真实库</b>守卫：自增、过期归零、过期写、批量读、删。
 *
 * <h2>为什么必须打真库</h2>
 * 计数器的正确性全在 SQL 里：
 * <ul>
 *   <li>「过期即归零」靠 {@code ON DUPLICATE KEY UPDATE ... IF(过期,0,Counter) + VALUES(Counter)}，
 *       写成「读出来加一再写回」在并发下丢更新，而<b>丢更新是静默的</b>（值偏小，不报错）；</li>
 *   <li>{@code FROM_UNIXTIME(?)} 的秒/毫秒搞错会让过期时间偏 1000 倍（永不生效或立刻生效）。</li>
 * </ul>
 * 这两类错在单元测试里看不出来，必须跑真 SQL。
 *
 * <h2>怎么跑（缺省跳过）</h2>
 * {@code -Dplatform.db.properties=<仓库外的 properties>}，含 {@code url} / {@code user} / {@code password}。
 * 用例自建表 {@code c_test_counter} 并在结束时删掉。
 */
public class DbCounterTest {

    private static final String PROPERTY = "platform.db.properties";

    private static final String TABLE = "c_test_counter";

    private static final long ID = 123456789L;

    private static DbCounter counter;

    private static Db db;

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
        db = new JdbcDb("counter-test",
                new DriverManagerDataSource(url, props.getProperty("user"), props.getProperty("password")));
        counter = new DbCounter("test", singleDbGroup(db), TABLE, "Id");
        counter.createTableIfNotExists();
    }

    @AfterClass
    public static void tearDown() {
        if (db != null) {
            try {
                db.executeCommand("DROP TABLE IF EXISTS `" + TABLE + "`");
            } catch (Throwable ignore) {
                // 清理失败不影响判据
            }
        }
    }

    private static DbGroup singleDbGroup(Db target) {
        return new DbGroup() {
            @Override
            public String getName() {
                return "counter-test";
            }

            @Override
            public Db getDb(long shardingId) {
                return target;
            }

            @Override
            public Db getDb(Object shardingObject) {
                return target;
            }

            @Override
            public Db getDefaultDb() {
                return target;
            }

            @Override
            public Collection<Db> getDbs() {
                return List.of(target);
            }

            @Override
            public Collection<Db> getDbs(String regexName) {
                return List.of(target);
            }
        };
    }

    @Test
    public void missingKeyIsZero() {
        assertEquals("没有的 key 读成 0（不是抛异常）", 0L, counter.getLong(ID, "never"));
    }

    @Test
    public void incrAccumulates() {
        assertEquals(1L, counter.incr(ID, "incr", 1));
        assertEquals(2L, counter.incr(ID, "incr", 1));
        assertEquals(12L, counter.incr(ID, "incr", 10));
        assertEquals("负数也要支持", 10L, counter.incr(ID, "incr", -2));
    }

    @Test
    public void setOverwrites() {
        counter.set(ID, "set", 5);
        counter.set(ID, "set", 7);
        assertEquals(7L, counter.getLong(ID, "set"));
    }

    @Test
    public void keyIsCaseSensitive() {
        counter.set(ID, "Gold", 1);
        counter.set(ID, "gold", 2);
        assertEquals("Key 用 utf8_bin：大小写是两个 key", 1L, counter.getLong(ID, "Gold"));
        assertEquals("Key 用 utf8_bin：大小写是两个 key", 2L, counter.getLong(ID, "gold"));
    }

    @Test
    public void expiredCounterReadsAsZeroAndIncrRestartsFromZero() {
        long pastMs = System.currentTimeMillis() - 60_000L;
        counter.setAndExpireAtTimestamp(ID, "daily", 99, pastMs);
        assertEquals("过期后读成 0", 0L, counter.getLong(ID, "daily"));
        assertEquals("过期后自增必须从 0 开始（不是 99+1）", 1L, counter.incr(ID, "daily", 1));
    }

    @Test
    public void incrAndExpireAtTimestampWritesBoth() {
        long futureMs = System.currentTimeMillis() + 3_600_000L;
        counter.incrAndExpireAtTimestamp(ID, "withExpire", 4, futureMs);
        assertEquals("未过期时要读得到", 4L, counter.getLong(ID, "withExpire"));
        counter.incrAndExpireAtTimestamp(ID, "withExpire", 6, futureMs);
        assertEquals("第二次自增继续累加", 10L, counter.getLong(ID, "withExpire"));
    }

    @Test
    public void batchReadAndDelete() {
        counter.set(ID, "a", 1);
        counter.set(ID, "b", 2);
        assertEquals(2, counter.getMap(ID, List.of("a", "b", "missing")).size());
        assertEquals(1L, (long) counter.getMap(ID, List.of("a", "b")).get("a"));

        assertTrue("删掉存在的 key 返回 true", counter.delete(ID, "a"));
        assertEquals(0L, counter.getLong(ID, "a"));
        assertFalse("删不存在的 key 返回 false", counter.delete(ID, "never"));
    }
}
