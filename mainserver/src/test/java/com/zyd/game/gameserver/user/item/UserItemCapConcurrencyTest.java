package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.item.SimpleItemCatalog;

/**
 * <b>上限在并发发放下是否真的守得住</b>（快照模式版）。
 *
 * <h2>它测的是哪一句话</h2>
 * 上限只能「写前算」（读缓存余额 + 本次增量），中间有窗口。挡住这个窗口的是
 * {@link UserItemWriteGate}：同一用户的写入被串行化。本用例让 8 个线程同时对<b>同一个用户</b>
 * 发同一种有上限的物品，断言：<b>成功数 = 上限</b>、余额 = 上限、命令记录条数 = 成功数。
 *
 * <h2>为什么必须连真库</h2>
 * 假存储（内存 Map）的读写是原子的，「读-算-写」之间的窗口根本不存在，用例会给出
 * 偏乐观的结论。这里用的是真实的快照缓存 + 真实的 SQL 落库；刷库顺序与生产一致
 * （余额快照 → 命令记录 → 流水）。
 *
 * <h2>它不测什么</h2>
 * 跨进程同时写同一用户（切服/移交）不在覆盖范围内 —— 那要先夺权，
 * 见 {@code reliable-delivery-design-2026-11-24.md} §3.2.4 ④。
 *
 * <p><b>缺省跳过</b>：本模块不声明 JDBC 驱动，用 {@code -Dplatform.db.properties=<仓库外文件>} 开启。
 */
public class UserItemCapConcurrencyTest {

    /** 测试库：与生产库 {@code platform_item} 分开。 */
    private static final String FIXTURE_DATABASE = "platform_test_item";

    private static final long USER_ID = 9527L;

    private static final int DEFINE_ID = 5;

    private static final long CAP = 100L;

    private static final int THREADS = 8;

    private static final int PER_THREAD = 25;

    private static Jdbc jdbc;

    @BeforeClass
    public static void openDatabase() {
        jdbc = ItemStoreTestDatabase.open(FIXTURE_DATABASE);
    }

    @Before
    @After
    public void cleanTables() {
        jdbc.update("DELETE FROM user_item WHERE UserId = ?", USER_ID);
        jdbc.update("DELETE FROM user_item_command WHERE UserId = ?", USER_ID);
        jdbc.update("DELETE FROM user_item_ledger WHERE UserId = ?", USER_ID);
    }

    /**
     * 离线闸门：不走 Actor，只走按 userId 的锁。
     *
     * <p>在线路径（Actor）的串行性由 {@code UserItemWriteGateTest} 钉住；这里要量的是
     * 「锁 + 快照缓存」这条组合在并发下是否守住上限。
     *
     * <p><b>等待给到 30 秒而不是 5 秒</b>：{@link ItemStoreTestDatabase} 用的是不池化的
     * {@code DriverManagerDataSource}，每次 SQL 都新开一条连接；18 模块并行压满机器时，
     * 5 秒的写锁等待可能被一次慢连接吃光。这里断言的是<b>上限守不守得住</b>，不是延迟。
     */
    private static UserItemWriteGate offlineGate() {
        return new UserItemWriteGate(userId -> false,
                (userId, work) -> {
                    work.run();
                    return ResultConst.SUCCESS;
                },
                30_000L);
    }

    @Test
    public void capHoldsWhenManyThreadsGrantToTheSameUser() throws Exception {
        SimpleItemCatalog catalog = SimpleItemCatalog.of(
                new ItemDefine(ItemType.CURRENCY, DEFINE_ID, CAP, true));
        ItemWriteTestFixture fixture = ItemWriteTestFixture.create(jdbc, catalog);
        UserItemService service = fixture.service;
        UserItemWriteGate gate = offlineGate();

        AtomicInteger successes = new AtomicInteger();
        AtomicInteger exceedLimit = new AtomicInteger();
        List<Throwable> failures = java.util.Collections.synchronizedList(new ArrayList<>());
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int thread = 0; thread < THREADS; thread++) {
                final int threadId = thread;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < PER_THREAD; i++) {
                        String commandId = "cap-" + threadId + "-" + i;
                        try {
                            ItemResult result = gate.call(USER_ID, () -> service.grant(
                                    ItemChangeContext.of(USER_ID, ItemChangeReason.GM_GRANT, commandId,
                                            List.of(Item.of(ItemType.CURRENCY, DEFINE_ID, 1)))));
                            if (result == ItemResult.SUCCESS) {
                                successes.incrementAndGet();
                            } else if (result == ItemResult.EXCEED_LIMIT) {
                                exceedLimit.incrementAndGet();
                            }
                        } catch (RuntimeException e) {
                            failures.add(e);
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(180, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertTrue("并发发放不该抛异常，实际：" + failures, failures.isEmpty());
        assertEquals("失败的方式必须是「超上限」，不能是别的结论：" + exceedLimit.get(), THREADS * PER_THREAD,
                successes.get() + exceedLimit.get());
        assertEquals("上限必须严格守住（并发下多发一条都算失败）", CAP, successes.get());
        assertEquals("缓存里的余额必须正好等于上限", CAP,
                fixture.itemStore.read(USER_ID, ItemType.CURRENCY).get(DEFINE_ID).longValue());

        fixture.flushAll();
        assertEquals("落库后的余额必须正好等于上限", CAP, amountOf());
        assertEquals("命令记录条数必须等于成功数（被拒绝的不记）", CAP, countCommands());
    }

    @Test
    public void secondRoundAfterReachingTheCapIsAllRejected() throws Exception {
        SimpleItemCatalog catalog = SimpleItemCatalog.of(
                new ItemDefine(ItemType.CURRENCY, DEFINE_ID, CAP, true));
        ItemWriteTestFixture fixture = ItemWriteTestFixture.create(jdbc, catalog);
        UserItemService service = fixture.service;
        UserItemWriteGate gate = offlineGate();

        for (int i = 0; i < CAP; i++) {
            final int index = i;
            assertEquals(ItemResult.SUCCESS, gate.call(USER_ID, () -> service.grant(
                    ItemChangeContext.of(USER_ID, ItemChangeReason.GM_GRANT, "fill-" + index,
                            List.of(Item.of(ItemType.CURRENCY, DEFINE_ID, 1))))));
        }
        for (int i = 0; i < 10; i++) {
            final int index = i;
            assertEquals("满了之后必须拒绝", ItemResult.EXCEED_LIMIT, gate.call(USER_ID,
                    () -> service.grant(ItemChangeContext.of(USER_ID, ItemChangeReason.GM_GRANT,
                            "after-" + index, List.of(Item.of(ItemType.CURRENCY, DEFINE_ID, 1))))));
        }

        fixture.flushAll();
        assertEquals(CAP, amountOf());
        assertEquals("被拒绝的命令不写命令记录", CAP, countCommands());
    }

    private static long amountOf() {
        List<Long> amounts = jdbc.query(
                "SELECT Amount FROM user_item WHERE UserId = ? AND ItemType = ? AND DefineId = ?",
                rs -> rs.getLong("Amount"), USER_ID, ItemType.CURRENCY.storageName(), DEFINE_ID);
        return amounts.isEmpty() ? 0L : amounts.get(0);
    }

    private static int countCommands() {
        return jdbc.query("SELECT COUNT(*) AS C FROM user_item_command WHERE UserId = ?",
                rs -> rs.getInt("C"), USER_ID).get(0);
    }
}
