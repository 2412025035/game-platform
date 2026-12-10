package com.zyd.game.gameserver.user.cache;

import com.zyd.game.gameserver.constant.UserPropKey;
import com.zyd.game.gameserver.user.UserImpl;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 离线缓存的四条生命周期规则（取出复用 / 换机器销毁 / 不可复用销毁 / 过期销毁）。
 *
 * <h2>为什么值得单独测</h2>
 * 这四条里只有第一条是「正常路径」，其余三条都是「销毁」—— 而销毁写错的两种方向都很难发现：
 * <ul>
 *   <li>该销毁没销毁 → 对象与其属性（连接、缓存、快照）长期驻留，现象是「跑得越久占用越高」；</li>
 *   <li>不该销毁却销毁 → 下次登录拿到一个已被关闭的对象，现象是「偶发空指针/连接已关闭」，
 *       而且发生在新会话上，看起来与登出无关。</li>
 * </ul>
 *
 * <h2>为什么不需要引擎</h2>
 * 本类只依赖 {@link OfflineUserCache} 与 {@link UserImpl}（构造只需 userId）。
 * 机器位置是入参，不从任何静态单例里取 —— 这也是把它从
 * {@code UserManager.takeOfflineUser} 里拆出来的直接原因。
 *
 * <h2>敏感性验证（1:1）</h2>
 * 把 {@link OfflineUserCache#takeOut} 里「换机器 → destroyQuietly」那两行删掉 →
 * {@link #takeOutDifferentMachineDestroysAndReturnsNull()} 失败（对象没被销毁，属性还在）；
 * 把 {@link OfflineUserCache#putBack} 的 {@code !isReusable()} 分支删掉 →
 * {@link #putBackUnreusableDestroysAndDoesNotCache()} 失败（不可复用对象被放进缓存）；
 * 把 {@code takeOut} 的换机器销毁挪回锁内 → {@link #takeOutDestroysOutsideTheCacheLock()} 失败
 * （{@code prune()} 被卡住的 close 阻塞）。
 */
public class OfflineUserCacheTest {

    private static final UserPropKey PROBE_PROP_KEY = UserPropKey.USER_DATA;
    private static final String MACHINE_A = "machine-a";
    private static final String MACHINE_B = "machine-b";
    private static final long TTL_1MS = 1L;

    @Test(timeout = 30_000L)
    public void takeOutSameMachineReusesObject() {
        AtomicInteger destroyed = new AtomicInteger();
        OfflineUserCache cache = new OfflineUserCache(8, 60_000L);
        UserImpl user = newUser(1L, destroyed);
        cache.putBack(user);
        assertEquals("放回缓存时不得销毁", 0, destroyed.get());
        assertEquals(1, cache.size());

        UserImpl taken = cache.takeOut(1L, MACHINE_A, MACHINE_A);

        assertSame("同机器必须复用同一个对象", user, taken);
        assertEquals("复用的对象不得销毁", 0, destroyed.get());
        assertEquals("取出后缓存必须为空", 0, cache.size());
        assertNotNull("复用对象的属性必须还在", taken.getUserPropDirectly(PROBE_PROP_KEY));
    }

    @Test(timeout = 30_000L)
    public void takeOutDifferentMachineDestroysAndReturnsNull() {
        AtomicInteger destroyed = new AtomicInteger();
        OfflineUserCache cache = new OfflineUserCache(8, 60_000L);
        UserImpl user = newUser(2L, destroyed);
        cache.putBack(user);

        UserImpl taken = cache.takeOut(2L, MACHINE_B, MACHINE_A);

        assertNull("换机器不得复用对象", taken);
        assertEquals("换机器必须销毁对象（属性属于旧机器）", 1, destroyed.get());
        assertNull("销毁后属性必须已释放", user.getUserPropDirectly(PROBE_PROP_KEY));
        assertEquals("对象不得留在缓存里", 0, cache.size());
    }

    @Test(timeout = 30_000L)
    public void takeOutUnknownUserReturnsNull() {
        AtomicInteger destroyed = new AtomicInteger();
        OfflineUserCache cache = new OfflineUserCache(8, 60_000L);
        cache.putBack(newUser(1L, destroyed));

        assertNull("缓存里没有这个用户时返回 null", cache.takeOut(99L, MACHINE_A, MACHINE_A));
        assertEquals("取不到不得误销毁别人的对象", 0, destroyed.get());
        assertEquals("原有缓存不能被影响", 1, cache.size());
    }

    @Test(timeout = 30_000L)
    public void putBackUnreusableDestroysAndDoesNotCache() {
        AtomicInteger destroyed = new AtomicInteger();
        OfflineUserCache cache = new OfflineUserCache(8, 60_000L);
        UserImpl user = newUser(3L, destroyed);
        user.setUnreusable(); // 例如被管理员踢下线

        cache.putBack(user);

        assertEquals("不可复用的对象必须销毁", 1, destroyed.get());
        assertEquals("不可复用的对象不得进缓存", 0, cache.size());
        assertNull("销毁后属性必须已释放", user.getUserPropDirectly(PROBE_PROP_KEY));
    }

    @Test(timeout = 30_000L)
    public void pruneDestroysExpiredEntry() throws Exception {
        AtomicInteger destroyed = new AtomicInteger();
        OfflineUserCache cache = new OfflineUserCache(8, TTL_1MS);
        UserImpl user = newUser(4L, destroyed);
        cache.putBack(user);
        assertEquals("刚放回时不得销毁", 0, destroyed.get());

        Thread.sleep(5L);
        cache.prune();

        assertEquals("过期项必须销毁", 1, destroyed.get());
        assertEquals("过期项必须移出缓存", 0, cache.size());
    }

    @Test(timeout = 30_000L)
    public void takeOutDestroysOutsideTheCacheLock() throws Exception {
        OfflineUserCache cache = new OfflineUserCache(8, 60_000L);
        CountDownLatch closeEntered = new CountDownLatch(1);
        CountDownLatch releaseClose = new CountDownLatch(1);
        UserImpl user = new UserImpl(5L);
        user.putUserProp(PROBE_PROP_KEY, (AutoCloseable) () -> {
            closeEntered.countDown();
            releaseClose.await(10, TimeUnit.SECONDS);
        });
        cache.putBack(user);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<UserImpl> take = executor.submit(() -> cache.takeOut(5L, MACHINE_B, MACHINE_A));
            assertTrue("换机器分支必须真的开始销毁（属性 close 被调用）",
                    closeEntered.await(5, TimeUnit.SECONDS));
            // close 仍被卡住：如果销毁在锁内，prune() 会排队到 releaseClose 之后。
            Future<?> prune = executor.submit(cache::prune);
            prune.get(5, TimeUnit.SECONDS);
            releaseClose.countDown();
            assertNull(take.get(5, TimeUnit.SECONDS));
        } finally {
            releaseClose.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    public void isSameMachineTreatsNullOrDifferentAsNotReusable() {
        assertTrue("相同机器位置必须判为可复用", OfflineUserCache.isSameMachine(MACHINE_A, MACHINE_A));
        assertFalse("不同机器位置必须判为不可复用", OfflineUserCache.isSameMachine(MACHINE_A, MACHINE_B));
        assertFalse("本机位置未知时按不可复用处理（宁可销毁也不复用错对象）",
                OfflineUserCache.isSameMachine(null, MACHINE_A));
        assertFalse("上次位置未知时按不可复用处理", OfflineUserCache.isSameMachine(MACHINE_A, null));
    }

    /** 造一个「销毁可被观察」的用户：挂一个计数用的 {@code AutoCloseable} 属性。 */
    private static UserImpl newUser(long userId, AtomicInteger destroyed) {
        UserImpl user = new UserImpl(userId);
        user.putUserProp(PROBE_PROP_KEY, (AutoCloseable) destroyed::incrementAndGet);
        return user;
    }
}
