package com.zyd.game.gameserver.id;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;

import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.JdbcDb;
import com.zyd.game.jdbc.DriverManagerDataSource;

/**
 * 两个发号器的<b>真实库</b>守卫：不重号、按步长批发、号段用尽要响亮失败。
 *
 * <h2>为什么必须打真库</h2>
 * 发号的唯一硬要求是<b>不重号</b>，而「不重号」全靠那一条条件更新（CAS）：
 * <pre>
 * UPDATE IdGenerator SET NextId = NextId + ? WHERE Name = ? AND NextId = ?
 * </pre>
 * 把它改成「读出来加一再写回」，单线程用例全绿、并发下悄悄发重号 ——
 * 而重号的后果是主键冲突（注册失败），或者更糟：两条业务数据指向同一个 id。
 * 所以这里必须有一个<b>多线程 + 真库</b>的用例。
 *
 * <h2>怎么跑（缺省跳过）</h2>
 * {@code -Dplatform.db.properties=<仓库外的 properties>}。用例在资源库临时插入
 * {@code __test_} 前缀的行，结束时删掉。
 */
public class IdGeneratorTest {

    private static final String PROPERTY = "platform.db.properties";

    private static final String GEN = "__test_single";

    private static final String WEIGHTED = "__test_weighted";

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
        // 发号表在资源库：把 URL 里的库名换成 resource（properties 里那个库是 game-platform 自己的）
        url = url.replaceFirst("(jdbc:mysql://[^/]+/)[^?]*", "$1resource");
        if (url.startsWith("jdbc:mysql:") && !url.contains("permitMysqlScheme")) {
            url = url + (url.contains("?") ? "&" : "?") + "permitMysqlScheme=true";
        }
        db = new JdbcDb("idgen-test",
                new DriverManagerDataSource(url, props.getProperty("user"), props.getProperty("password")));
        resetRows();
    }

    @AfterClass
    public static void tearDown() {
        if (db == null) {
            return;
        }
        try {
            db.executeCommand("DELETE FROM `idgenerator` WHERE `Name` = ?", new Object[]{GEN});
            db.executeCommand("DELETE FROM `idgeneratorw` WHERE `Name` = ?", new Object[]{WEIGHTED});
        } catch (Throwable ignore) {
            // 清理失败不影响判据
        }
    }

    /** 每个用例都从干净的号段开始：否则「从 1 开始」这类断言会随执行顺序飘。 */
    private static void resetRows() {
        db.executeCommand("DELETE FROM `idgenerator` WHERE `Name` = ?", new Object[]{GEN});
        db.executeCommand("INSERT INTO `idgenerator`(`Name`,`InitId`,`MaxId`,`Step`,`NextId`,`Description`) "
                + "VALUES(?,1,1000,10,1,'test')", new Object[]{GEN});
        db.executeCommand("DELETE FROM `idgeneratorw` WHERE `Name` = ?", new Object[]{WEIGHTED});
        db.executeCommand("INSERT INTO `idgeneratorw`(`Name`,`InitId`,`MaxId`,`Step`,`Weight`,`NextId`,`Description`) "
                + "VALUES(?,1001,1100,10,1,1001,'test')", new Object[]{WEIGHTED});
        db.executeCommand("INSERT INTO `idgeneratorw`(`Name`,`InitId`,`MaxId`,`Step`,`Weight`,`NextId`,`Description`) "
                + "VALUES(?,2001,2100,10,1,2001,'test')", new Object[]{WEIGHTED});
    }

    @Test
    public void singleGeneratorStartsAtInitAndIncrements() {
        resetRows();
        DbIdGenerator generator = new DbIdGenerator(GEN, db);
        assertEquals(1L, generator.nextId());
        assertEquals(2L, generator.nextId());
        long[] batch = generator.nextIds(3);
        assertEquals("批量要连续", 3, batch.length);
        assertEquals(3L, batch[0]);
        assertEquals(5L, batch[2]);
    }

    @Test
    public void singleGeneratorNeverDuplicatesUnderConcurrency() throws Exception {
        resetRows();
        DbIdGenerator generator = new DbIdGenerator(GEN, db);
        int threads = 4;
        int perThread = 50;
        Set<Long> all = ConcurrentHashMap.newKeySet();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        all.add(generator.nextId());
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }).start();
        }
        start.countDown();
        done.await();
        assertEquals("并发发号不得重号（重号 = 主键冲突或数据串号）", threads * perThread, all.size());
    }

    @Test
    public void singleGeneratorFailsLoudlyWhenExhausted() {
        db.executeCommand("DELETE FROM `idgenerator` WHERE `Name` = ?", new Object[]{GEN});
        db.executeCommand("INSERT INTO `idgenerator`(`Name`,`InitId`,`MaxId`,`Step`,`NextId`,`Description`) "
                + "VALUES(?,1,2,10,1,'test')", new Object[]{GEN});
        DbIdGenerator generator = new DbIdGenerator(GEN, db);
        assertEquals(1L, generator.nextId());
        assertEquals(2L, generator.nextId());
        try {
            generator.nextId();
            org.junit.Assert.fail("号段用尽必须抛，不能返回越界值");
        } catch (IllegalStateException expected) {
            assertTrue("异常里要带生成器名：" + expected.getMessage(), expected.getMessage().contains(GEN));
        }
    }

    @Test
    public void weightedGeneratorPicksWithinRangesAndNeverDuplicates() {
        resetRows();
        DbWeightedIdGenerator generator = new DbWeightedIdGenerator(WEIGHTED, db);
        Set<Long> seen = new HashSet<Long>();
        for (int i = 0; i < 40; i++) {
            long id = generator.nextId();
            assertTrue("号必须落在已配置的段里（1001-1100 / 2001-2100），实际 " + id,
                    (id >= 1001 && id <= 1100) || (id >= 2001 && id <= 2100));
            assertTrue("不得重号，重复 id=" + id, seen.add(id));
        }
    }
}
