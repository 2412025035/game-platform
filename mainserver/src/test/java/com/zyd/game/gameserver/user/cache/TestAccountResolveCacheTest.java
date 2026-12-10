package com.zyd.game.gameserver.user.cache;

import com.zyd.game.gameserver.user.*;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Before;
import org.junit.Test;

/**
 * 测试登录账号解析的<b>单飞</b>语义：同一账号（同一区服）只解析一次。
 *
 * <h2>为什么这条要单独测</h2>
 * 被测的缺陷在真实环境里的表现是「同一账号建出多个用户」，而它的根因是
 * <b>check-then-act 没有互斥</b>。这类缺陷用「跑一遍看结果」测不出来 ——
 * 单线程永远只有一个结果，必须<b>同时</b>发起才暴露。所以这里的断言不是「返回值对不对」，
 * 而是「映射函数被调了几次」：调用两次就可能建两个账号。
 *
 * <h2>为什么不需要引擎</h2>
 * {@link TestAccountResolveCache} 只依赖 {@link java.util.concurrent.ConcurrentHashMap}，
 * 真正的「查或建」逻辑由调用方以 {@code Supplier} 传入。用例里用计数器替身即可，
 * 不需要 DB / 引擎配置 —— 这与 {@code UserManager} 那种「类初始化就读引擎配置」的单例相反。
 *
 * <h2>这里的用例证明了什么、没证明什么</h2>
 * 证明：同一个 key 的解析函数在并发下只执行一次；null 结果不会被缓存成永久结论；
 * 不同 key 互不影响。没证明：真实建号 SQL 的正确性（那由端到端登录探针在真实库上验证；
 * 外部引擎的 {@code XtConcurrencyProbe} 已随 userjob 路径删除）。
 */
public class TestAccountResolveCacheTest {

    @Before
    public void setUp() {
        TestAccountResolveCache.clear();
    }

    /**
     * 8 条线程同一瞬间解析同一个账号：映射函数必须只被调用一次。
     *
     * <p>用栅栏而不是让线程池自己排：线程池启动间隔可达数十毫秒，
     * 那点错开足以让第一个线程走完全程，于是「并发」根本没发生（这正是原缺陷难以复现的原因）。
     */
    @Test
    public void concurrentSameAccountResolvesOnce() throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final int threads = 8;
        final Long expected = 17000000L;
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<Long>> futures = new ArrayList<Future<Long>>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    startGate.await();
                    return TestAccountResolveCache.resolveAccountId("probe_same", () -> {
                        calls.incrementAndGet();
                        return expected;
                    });
                }));
            }
            startGate.countDown();
            Set<Long> results = new HashSet<Long>();
            for (Future<Long> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            assertEquals("映射函数只能执行一次，否则并发下会建出多个账号", 1, calls.get());
            assertEquals("所有线程必须拿到同一个账号 id", 1, results.size());
            assertTrue(results.contains(expected));
        } finally {
            pool.shutdownNow();
        }
    }

    /** null 表示「这次解析失败」，不能被缓存成永久结论：下一次调用必须重新执行映射函数。 */
    @Test
    public void nullResultIsNotCached() {
        final AtomicInteger calls = new AtomicInteger();
        Long first = TestAccountResolveCache.resolveAccountId("probe_null", () -> {
            calls.incrementAndGet();
            return null;
        });
        Long second = TestAccountResolveCache.resolveAccountId("probe_null", () -> {
            calls.incrementAndGet();
            return 7L;
        });
        assertNull("第一次解析失败应返回 null", first);
        assertEquals(Long.valueOf(7L), second);
        assertEquals("失败结果不该被缓存", 2, calls.get());
        assertEquals(1, TestAccountResolveCache.cachedAccountCount());
    }

    /** 不同账号互不影响：一个账号的映射函数不能被另一个账号的解析吃掉。 */
    @Test
    public void differentAccountsResolveIndependently() {
        final AtomicInteger calls = new AtomicInteger();
        Long a = TestAccountResolveCache.resolveAccountId("probe_a", () -> {
            calls.incrementAndGet();
            return 1L;
        });
        Long b = TestAccountResolveCache.resolveAccountId("probe_b", () -> {
            calls.incrementAndGet();
            return 2L;
        });
        assertEquals(Long.valueOf(1L), a);
        assertEquals(Long.valueOf(2L), b);
        assertEquals(2, calls.get());
        assertEquals(2, TestAccountResolveCache.cachedAccountCount());
    }

    /**
     * userId 的 key 是「账号 id + 区服」：合服时同一账号在不同区服是不同的 userId，
     * 用账号名做 key 会把两个区服的 userId 混成一个。
     */
    @Test
    public void userIdKeyedByAccountAndZone() {
        final AtomicInteger calls = new AtomicInteger();
        Long zoneA = TestAccountResolveCache.resolveUserId(9L, 18, () -> {
            calls.incrementAndGet();
            return 100L;
        });
        Long zoneB = TestAccountResolveCache.resolveUserId(9L, 19, () -> {
            calls.incrementAndGet();
            return 200L;
        });
        Long zoneAAgain = TestAccountResolveCache.resolveUserId(9L, 18, () -> {
            calls.incrementAndGet();
            return 999L;
        });
        assertEquals(Long.valueOf(100L), zoneA);
        assertEquals(Long.valueOf(200L), zoneB);
        assertEquals("同账号同区服第二次必须命中缓存，不能再解析", Long.valueOf(100L), zoneAAgain);
        assertEquals(2, calls.get());
        assertEquals(2, TestAccountResolveCache.cachedUserCount());
    }

    /** 账号名为 null 时直接透传（不缓存）：这是「参数不合法」的路径，不该污染缓存。 */
    @Test
    public void nullAccountBypassesCache() {
        final AtomicInteger calls = new AtomicInteger();
        Long first = TestAccountResolveCache.resolveAccountId(null, () -> {
            calls.incrementAndGet();
            return 5L;
        });
        Long second = TestAccountResolveCache.resolveAccountId(null, () -> {
            calls.incrementAndGet();
            return 6L;
        });
        assertEquals(Long.valueOf(5L), first);
        assertEquals(Long.valueOf(6L), second);
        assertEquals("null 账号不进缓存，每次都要走持久路径", 2, calls.get());
        assertEquals(0, TestAccountResolveCache.cachedAccountCount());
    }

    /** clear 要同时清两个缓存（用例之间互不干扰的前提）。 */
    @Test
    public void clearResetsBothCaches() {
        TestAccountResolveCache.resolveAccountId("probe_c", () -> 1L);
        TestAccountResolveCache.resolveUserId(1L, 18, () -> 2L);
        assertEquals(1, TestAccountResolveCache.cachedAccountCount());
        assertEquals(1, TestAccountResolveCache.cachedUserCount());
        TestAccountResolveCache.clear();
        assertEquals(0, TestAccountResolveCache.cachedAccountCount());
        assertEquals(0, TestAccountResolveCache.cachedUserCount());
    }
}
