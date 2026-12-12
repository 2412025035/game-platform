package com.zyd.game.gameserver.id;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;

import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.DbSqlExecutor;
import com.zyd.game.gameserver.db.runtime.JdbcDb;
import com.zyd.game.gameserver.db.runtime.ResultSetConvertor;
import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;
import com.zyd.game.jdbc.DriverManagerDataSource;

/**
 * {@link ZoneUserSeqGenerator} 对<b>真实库</b> {@code resource.zone_user_seq} 的行为。
 *
 * <h2>为什么内存用例之外还要打真库</h2>
 * 内存假执行器只验证了「条件更新的返回值被正确解读」，验证不了两件真库才有的事：
 * <ul>
 *   <li>表结构与 SQL 对得上（{@code zone_id} / {@code next_seq} 的类型与 {@code UNSIGNED}）；</li>
 *   <li><b>换一个进程</b>（这里是换一个生成器实例）会从表里接着发号，而不是从 1 重新开始 ——
 *       若号段不落库，重启后会把已经发出去的号再发一遍。</li>
 * </ul>
 *
 * <h2>怎么跑（缺省跳过）</h2>
 * {@code -Dplatform.db.properties=<仓库外的 properties>}（含 {@code url} / {@code user} / {@code password}）。
 * 用例把 URL 的库名换成 {@code resource}，只用<b>临时区号 991</b> 发号，结束时删掉该行 ——
 * 不碰任何真实区服的号段。
 *
 * <p>若 {@code resource} 还是旧结构（15 张表、没有 {@code zone_user_seq}），本用例会明确报
 * 「先重建 resource」而不是抛一条看不懂的 SQL 异常。
 */
public class ZoneUserSeqGeneratorRealDbTest {

    private static final String PROPERTY = "platform.db.properties";

    /** 临时区号：不可能是真实区服，避免与线上号段混淆。 */
    private static final int TEST_ZONE_ID = 991;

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
        // 号段表在资源库：把 URL 里的库名换成 resource（properties 里那个库是业务库）
        url = url.replaceFirst("(jdbc:mysql://[^/]+/)[^?]*", "$1resource");
        if (url.startsWith("jdbc:mysql:") && !url.contains("permitMysqlScheme")) {
            url = url + (url.contains("?") ? "&" : "?") + "permitMysqlScheme=true";
        }
        db = new JdbcDb("zone-user-seq-test",
                new DriverManagerDataSource(url, props.getProperty("user"), props.getProperty("password")));
        try {
            db.executeQuery("SELECT next_seq FROM zone_user_seq WHERE zone_id = ?", new Object[]{TEST_ZONE_ID},
                    rs -> { });
        } catch (RuntimeException e) {
            throw new IllegalStateException("<ZoneUserSeqGeneratorRealDbTest> 资源库缺 zone_user_seq 表："
                    + "先执行 OpenServerMain 初始化/补全 resource（见 db/schema/05-resource.schema.sql）；"
                    + "确需删档重建时用 RecreateServerMain --scope=zone --confirm=<令牌>", e);
        }
        deleteTestRow();
    }

    @AfterClass
    public static void tearDown() {
        if (db == null) {
            return;
        }
        try {
            deleteTestRow();
        } catch (Throwable ignore) {
            // 清理失败不影响判据
        }
    }

    private static void deleteTestRow() {
        db.executeCommand("DELETE FROM zone_user_seq WHERE zone_id = ?", new Object[]{TEST_ZONE_ID});
    }

    private static ZoneUserSeqGenerator newGenerator(int step) {
        return new ZoneUserSeqGenerator(new DbSqlExecutor(db), step);
    }

    @Test
    public void allocatesIdsWithZonePrefixAndAdvancesTheSegment() {
        deleteTestRow();
        ZoneUserSeqGenerator generator = newGenerator(5);

        long first = generator.nextUserId(TEST_ZONE_ID);
        long second = generator.nextUserId(TEST_ZONE_ID);
        long third = generator.nextUserId(TEST_ZONE_ID);

        assertEquals("991 服第 1 号", ZoneUserIdCodec.encode(TEST_ZONE_ID, 1), first);
        assertEquals(ZoneUserIdCodec.encode(TEST_ZONE_ID, 2), second);
        assertEquals(ZoneUserIdCodec.encode(TEST_ZONE_ID, 3), third);
        assertEquals(TEST_ZONE_ID, ZoneUserIdCodec.originZoneIdOf(first));
        assertEquals("step=5 批出去一整段，表里 next_seq 前进到 6",
                6L, nextSeqInTable());
    }

    @Test
    public void newGeneratorContinuesFromTheTableInsteadOfRestartingAtOne() {
        deleteTestRow();
        ZoneUserSeqGenerator firstProcess = newGenerator(2);
        firstProcess.nextUserId(TEST_ZONE_ID);
        firstProcess.nextUserId(TEST_ZONE_ID);

        // 模拟「进程重启」：新实例没有任何内存号段，只能从表里接着发
        ZoneUserSeqGenerator secondProcess = newGenerator(2);
        long afterRestart = secondProcess.nextUserId(TEST_ZONE_ID);

        assertEquals("重启后不能从 1 重发（那会覆盖已发出去的号）",
                ZoneUserIdCodec.encode(TEST_ZONE_ID, 3), afterRestart);
    }

    @Test
    public void concurrentAllocationAcrossGeneratorsNeverDuplicates() throws Exception {
        deleteTestRow();
        final int generators = 4;
        final int perGenerator = 25;
        final Set<Long> collected = new HashSet<Long>();
        final java.util.concurrent.atomic.AtomicInteger failures = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        Thread[] threads = new Thread[generators];
        for (int i = 0; i < generators; i++) {
            final ZoneUserSeqGenerator generator = newGenerator(5);
            threads[i] = new Thread(() -> {
                try {
                    start.await();
                    for (int n = 0; n < perGenerator; n++) {
                        long id = generator.nextUserId(TEST_ZONE_ID);
                        synchronized (collected) {
                            if (!collected.add(Long.valueOf(id))) {
                                failures.incrementAndGet();
                            }
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (RuntimeException e) {
                    failures.incrementAndGet();
                }
            }, "zone-seq-" + i);
            threads[i].start();
        }
        start.countDown();
        for (Thread thread : threads) {
            thread.join(60_000L);
            assertTrue("发号线程必须在超时内结束", !thread.isAlive());
        }

        assertEquals("跨生成器并发不得重号", 0, failures.get());
        assertEquals(generators * perGenerator, collected.size());
    }

    private static long nextSeqInTable() {
        Long value = db.executeQueryObject("SELECT next_seq FROM zone_user_seq WHERE zone_id = ?",
                new Object[]{TEST_ZONE_ID}, ResultSetConvertor.LONG);
        assertTrue("号段行必须存在：zone_id=" + TEST_ZONE_ID, value != null);
        return value.longValue();
    }
}
