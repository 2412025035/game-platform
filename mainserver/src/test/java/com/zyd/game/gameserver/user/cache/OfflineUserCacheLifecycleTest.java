package com.zyd.game.gameserver.user.cache;

import com.zyd.game.base.util.FifoCache;
import com.zyd.game.gameserver.constant.UserPropKey;
import com.zyd.game.gameserver.user.UserImpl;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 离线用户缓存<b>淘汰即销毁</b>的回归 —— {@link UserImpl#finalize()} 的注释说的正是这件事
 * （「正常路径下对象在离开离线缓存时就已被销毁，finalize 只是兜底」）。
 *
 * <h2>为什么必须有这条用例</h2>
 * 淘汰有两条路（过期 / 容量挤出），两条路都<b>不会报错</b>，只是对象的属性
 * （{@code UserPropKey} 里的对象与 {@code AutoCloseable} 资源）悄悄留在内存里 ——
 * 现象是「跑得越久占用越高」，而日志上什么都看不到。
 *
 * <p>三条用例分别守三件事：
 * <ol>
 *   <li>过期淘汰（{@code EXPIRED}）必须销毁；</li>
 *   <li>容量满挤出（{@code STRATEGY_WEED_OUT}）必须销毁；</li>
 *   <li>显式 {@code remove}（{@code MANUAL_REMOVE}）<b>不得</b>销毁 ——
 *       {@code UserManager#takeOfflineUser} 就是「先 remove 再复用」，
 *       在那里销毁会把即将复用的对象关掉。</li>
 * </ol>
 *
 * <h2>为什么只碰 OfflineUserCacheLifecycle</h2>
 * {@code UserManager} 是进程单例，类初始化会去读 {@code ServerEngine} 的配置（未初始化直接 NPE）。
 * 本用例只构造 {@link UserImpl} 与缓存本身，不引用 {@code UserManager}，
 * 因此不需要起引擎 —— 这也是当初把这段逻辑从 {@code UserManager} 里抽出来的原因。
 *
 * <h2>敏感性验证（1:1）</h2>
 * 把 {@code OfflineUserCacheLifecycle.create} 里的 {@code setRemoveCallback} 整段删掉 →
 * 前两条用例失败（{@code destroyed} 保持 0）；把 {@code MANUAL_REMOVE} 也纳入销毁 →
 * 第三条失败（{@code takeOfflineUser} 的复用路径会被关掉）。
 */
public class OfflineUserCacheLifecycleTest {

    /** 借一个键挂「可观察的属性」；本用例的流程不会用到它的业务语义。 */
    private static final UserPropKey PROBE_PROP_KEY = UserPropKey.USER_DATA;

    /** 短 TTL：让「过期」在用例里可复现（缓存按毫秒判定）。 */
    private static final long TTL_1MS = 1L;

    @Test(timeout = 30_000L)
    public void shouldDestroyUserWhenEvictedByExpiry() throws Exception {
        AtomicInteger destroyed = new AtomicInteger();
        FifoCache<Long, UserImpl> cache = OfflineUserCacheLifecycle.create(8);
        UserImpl user = newUser(1L, destroyed);
        cache.put(1L, user, TTL_1MS);
        assertEquals("刚放入缓存时不得销毁", 0, destroyed.get());

        Thread.sleep(5L);
        cache.prune();

        assertEquals("过期淘汰必须销毁 UserImpl（否则属性只能等 finalize）", 1, destroyed.get());
        assertNull("销毁后属性必须已释放", user.getUserPropDirectly(PROBE_PROP_KEY));
        assertEquals("被淘汰的对象不得留在缓存里", 0, cache.size());
    }

    @Test(timeout = 30_000L)
    public void shouldDestroyUserWhenEvictedByCapacity() {
        AtomicInteger destroyed = new AtomicInteger();
        FifoCache<Long, UserImpl> cache = OfflineUserCacheLifecycle.create(1);
        UserImpl evicted = newUser(1L, destroyed);
        cache.put(1L, evicted);
        assertEquals("刚放入缓存时不得销毁", 0, destroyed.get());

        // 容量为 1，再放一个就会把先放的挤出去
        cache.put(2L, newUser(2L, new AtomicInteger()));

        assertEquals("容量满挤出必须销毁被挤出的 UserImpl", 1, destroyed.get());
        assertNotNull("后放入的对象必须还在缓存里", cache.get(2L));
        assertEquals("缓存里应只剩一个", 1, cache.size());
    }

    @Test(timeout = 30_000L)
    public void shouldNotDestroyUserWhenRemovedExplicitly() {
        AtomicInteger destroyed = new AtomicInteger();
        FifoCache<Long, UserImpl> cache = OfflineUserCacheLifecycle.create(8);
        UserImpl user = newUser(1L, destroyed);
        cache.put(1L, user);

        cache.remove(1L);

        assertEquals("显式 remove 不得销毁对象（takeOfflineUser 要靠它复用）", 0, destroyed.get());
        assertNotNull("对象必须仍可用（属性还在）", user.getUserPropDirectly(PROBE_PROP_KEY));
        assertEquals("对象必须已从缓存里摘掉", 0, cache.size());
    }

    /** 造一个「销毁可被观察」的用户：挂一个计数用的 {@code AutoCloseable} 属性。 */
    private static UserImpl newUser(long userId, AtomicInteger destroyed) {
        UserImpl user = new UserImpl(userId);
        user.putUserProp(PROBE_PROP_KEY, (AutoCloseable) destroyed::incrementAndGet);
        return user;
    }
}
