package com.zyd.game.gameserver.db.runtime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import javax.sql.DataSource;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.gameserver.db.config.ConnPoolSpec;
import com.zyd.game.gameserver.db.config.DbGroupSpec;
import com.zyd.game.gameserver.db.config.DbSpec;

/**
 * {@link DbManager} 的<b>懒建池</b>语义（纯逻辑：注入记账的假池工厂，不连任何库）。
 *
 * <h2>为什么值得单独测</h2>
 * 云 MySQL 的 {@code max_connections} 是硬配额。若 {@code init} 就把配置里所有逻辑库的池建起来，
 * 一个只承载两个单元的进程也会拉起全量连接（基线 14 库 × {@code minimumIdle=20} = 280 条），
 * 多进程部署直接顶满实例。三条不变量都是<b>不会抛异常</b>的：
 * <ul>
 *   <li>{@code init} 之后池数必须为 0（否则懒建没生效）；</li>
 *   <li>同一份 {@link ConnPoolSpec} 只能建<b>一个</b>池（否则多出来的池没人关，连接一直挂着）；</li>
 *   <li>并发首次访问只能建一次池（否则 {@code getPoolCreateCount} 大于 {@code getPoolCount}）。</li>
 * </ul>
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link DbManager#init} 改成在登记循环里直接调 {@code poolFactory.create(...)}
 * （即恢复「急切建池」）→ {@link #initRegistersButCreatesNoPool()} 红
 * （实测 {@code expected:<0> but was:<3>}）。
 */
public class DbManagerLazyPoolTest {

    private static final String GROUP = "g";

    private DbManager manager;

    private RecordingPoolFactory factory;

    @Before
    public void setUp() {
        manager = new DbManager();
        factory = new RecordingPoolFactory();
        manager.setPoolFactory(factory);
        manager.init(specs());
    }

    @Test
    public void initRegistersButCreatesNoPool() {
        assertEquals("10 个逻辑库全部登记", 10, manager.getRegisteredDbCount());
        assertEquals("init 阶段一个池都不建", 0, manager.getPoolCount());
        assertEquals(0, manager.getPoolCreateCount());
        assertEquals("还没有任何库被访问过", 0, manager.getActiveDbCount());
        assertEquals(0, factory.createCount.get());
        assertEquals("组内库个数不需要建池就能算出来", 10, manager.getDbGroup(GROUP).getDbCount());
    }

    @Test
    public void firstAccessCreatesOnePoolAndSameSpecSharesIt() {
        manager.getDb("g_0");

        assertEquals(1, manager.getPoolCount());
        assertEquals(1, manager.getPoolCreateCount());
        assertEquals(1, manager.getActiveDbCount());

        manager.getDb("g_1");

        assertEquals("同实例的另一个逻辑库共用同一个池", 1, manager.getPoolCount());
        assertEquals(1, manager.getPoolCreateCount());
        assertEquals("但它是独立的逻辑库", 2, manager.getActiveDbCount());
    }

    @Test
    public void differentInstanceCreatesAnotherPool() {
        manager.getDb("g_0");
        manager.getDb("g_5");

        assertEquals("两个不同实例 → 两个池", 2, manager.getPoolCount());
        assertEquals(2, manager.getPoolCreateCount());
    }

    @Test
    public void groupLookupAlsoLazilyCreatesOnlyTheSelectedPool() {
        // IdSingleDbGroup：id=1 → 别名 g_0
        Db db = manager.getDbGroup(GROUP).getDb(1L);

        assertNotNull(db);
        assertEquals("g_0", db.getName());
        assertEquals("只建被选中那一个池", 1, manager.getPoolCount());
    }

    @Test
    public void concurrentFirstAccessCreatesExactlyOnePool() throws Exception {
        final int threadCount = 16;
        CountDownLatch startGate = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<Thread>(threadCount);
        final AtomicInteger failures = new AtomicInteger();
        for (int t = 0; t < threadCount; t++) {
            Thread thread = new Thread(() -> {
                try {
                    startGate.await();
                    manager.getDb("g_9");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (RuntimeException e) {
                    failures.incrementAndGet();
                }
            }, "lazy-pool-" + t);
            threads.add(thread);
            thread.start();
        }
        startGate.countDown();
        for (Thread thread : threads) {
            thread.join(30_000L);
            assertTrue("并发建池线程必须在超时内结束", !thread.isAlive());
        }

        assertEquals("并发首次访问不能报错", 0, failures.get());
        assertEquals("同一个池参数只能建一个池", 1, manager.getPoolCreateCount());
        assertEquals(1, manager.getPoolCount());
    }

    @Test
    public void asSqlExecutorSharesTheSamePoolAndDb() {
        DbSqlExecutor first = (DbSqlExecutor) manager.asSqlExecutor("g_2");
        DbSqlExecutor second = (DbSqlExecutor) manager.asSqlExecutor("g_2");

        assertEquals("同一个池", 1, manager.getPoolCount());
        assertEquals("同一个池参数只建一次", 1, manager.getPoolCreateCount());
        assertSame("适配器应当缓存", first, second);
        assertSame("适配器背后的库就是 getDb 返回的那个", manager.getDb("g_2"), first.db());
    }

    @Test
    public void destroyClosesEveryPoolAndFurtherAccessFailsLoudly() {
        manager.getDb("g_0");
        manager.getDb("g_5");
        assertEquals(2, manager.getPoolCount());

        manager.destroy();

        assertEquals("destroy 必须关掉全部池", 2, factory.closeCount.get());
        assertEquals(0, manager.getPoolCount());
        assertEquals(0, manager.getRegisteredDbCount());
        try {
            manager.getDb("g_0");
            fail("destroy 之后取库必须抛，而不是悄悄重建池");
        } catch (IllegalStateException expected) {
            assertTrue("消息要点明已销毁：" + expected.getMessage(),
                    expected.getMessage().contains("已经销毁"));
        }
    }

    @Test
    public void closeUnusedPoolsKeepsActiveAndEvictsTheRest() {
        manager.getDb("g_0");   // spec A
        manager.getDb("g_5");   // spec B
        assertEquals(2, manager.getPoolCount());

        int closed = manager.closeUnusedPools(new HashSet<String>(Collections.singletonList("g_0")));

        assertEquals("只关掉没人用的那个池", 1, closed);
        assertEquals(1, manager.getPoolCount());
        assertEquals("被卸载的库要从缓存里剔除", 1, manager.getActiveDbCount());
        assertEquals(1, factory.closeCount.get());

        // 迁回来还能用：重新懒建，而不是拿到一个已被关闭的池
        manager.getDb("g_5");
        assertEquals(2, manager.getPoolCount());
        assertEquals("重建算一次新的建池", 3, manager.getPoolCreateCount());
    }

    @Test
    public void unknownDbFailsLoudlyAndListsRegisteredNames() {
        try {
            manager.getDb("no_such_db");
            fail("取不到库必须抛");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("no_such_db"));
            assertTrue("消息要列出已登记的名字", expected.getMessage().contains("g_0"));
        }
    }

    @Test
    public void doubleInitFailsLoudly() {
        try {
            manager.init(specs());
            fail("重复初始化必须抛（说明有人绕过了启动链）");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("已经初始化"));
        }
    }

    // ========== 夹具 ==========

    /** 10 个逻辑库、3 份不同的池参数：g_0..g_3 → A，g_4..g_6 → B，g_7..g_9 → C。 */
    private static List<DbGroupSpec> specs() {
        ConnPoolSpec specA = pool("jdbc:mysql://hostA:3306/?useSSL=false", "a");
        ConnPoolSpec specB = pool("jdbc:mysql://hostB:3306/?useSSL=false", "b");
        ConnPoolSpec specC = pool("jdbc:mysql://hostC:3306/?useSSL=false", "c");
        List<DbSpec> dbs = new ArrayList<DbSpec>();
        for (int i = 0; i < 10; i++) {
            ConnPoolSpec spec = i <= 3 ? specA : (i <= 6 ? specB : specC);
            dbs.add(new DbSpec(GROUP + "_" + i, "real_" + i, GROUP, false, false, false,
                    Collections.singletonList(spec)));
        }
        Map<String, String> props = new LinkedHashMap<String, String>();
        return Collections.singletonList(new DbGroupSpec("IdSingleDbGroup", GROUP, props, dbs));
    }

    private static ConnPoolSpec pool(String url, String user) {
        return new ConnPoolSpec("hikari", "", url, user, "pwd", Collections.<String, String>emptyMap());
    }

    /** 记账用的假池工厂：不连库，只记建了几个、关了几个。 */
    private static final class RecordingPoolFactory implements PoolFactory {

        private final AtomicInteger createCount = new AtomicInteger();

        private final AtomicInteger closeCount = new AtomicInteger();

        @Override
        public PoolEntry create(ConnPoolSpec spec, String poolNameHint) {
            createCount.incrementAndGet();
            return new PoolEntry(new NeverConnectedDataSource(), closeCount::incrementAndGet);
        }
    }

    /** 数据源只被 {@link JdbcDb} 持有；本用例不发 SQL，所以取连接直接抛。 */
    private static final class NeverConnectedDataSource implements DataSource {

        @Override
        public Connection getConnection() {
            throw new UnsupportedOperationException("纯逻辑用例不连库");
        }

        @Override
        public Connection getConnection(String username, String password) {
            throw new UnsupportedOperationException("纯逻辑用例不连库");
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {
        }

        @Override
        public void setLoginTimeout(int seconds) {
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException("纯逻辑用例不连库");
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("纯逻辑用例不连库");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }

}
