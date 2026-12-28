package com.zyd.game.gameserver.user.cache;

import com.zyd.game.base.util.FifoCache;
import com.zyd.game.gameserver.constant.UserPropKey;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserImpl;
import com.zyd.game.gameserver.user.UserManager;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 离线用户缓存：把「取出复用 / 放回 / 淘汰销毁」这套判断收在一处。
 *
 * <p><b>为什么从 {@link UserManager} 里拆出来</b>：{@code UserManager} 是进程单例，
 * 类初始化要读配置（配置链未就绪时直接 NPE），于是「换机器不复用就销毁」这类判断
 * 此前没有任何用例覆盖 —— 而它恰好是「对象泄漏」最容易发生的地方。
 * 拆出来后本类只依赖缓存与 {@link UserImpl}，可以脱机断言。
 *
 * <p><b>四条生命周期规则</b>（与 {@link OfflineUserCacheLifecycle} 的分工）：
 * <ol>
 *   <li>取出且<b>同机器</b> → 归还对象（{@code checkOut4OfflineCache} 复位标志），<b>不销毁</b>；</li>
 *   <li>取出但<b>换机器</b> → 销毁（对象里的属性与连接属于旧机器，不能带过去）；</li>
 *   <li>放回但<b>不可复用</b>（被管理员踢过） → 销毁，不进缓存；</li>
 *   <li>留在缓存里被<b>过期 / 容量挤出</b> → 由 {@link OfflineUserCacheLifecycle} 的淘汰回调销毁。</li>
 * </ol>
 *
 * <p><b>并发</b>：所有写/复合读操作都在显式 {@link ReentrantLock}（{@code cacheLock}）内互斥
 * （替代原先的 {@code synchronized (cache)}，遵循模块禁用 {@code synchronized} 约定）。
 * <b>换机器的销毁不在 {@code takeOut} 的锁内执行</b>：先摘下对象、出锁后再
 * {@link OfflineUserCacheLifecycle#destroyQuietly} —— {@code close()} 会跑用户属性里的任意
 * {@code AutoCloseable}，放在锁内会让其它线程（{@code putBack} / {@code prune} / {@code remove}）排队；
 * 对象此刻已摘下，锁外销毁不会与任何人竞争（用例 {@code takeOutDestroysOutsideTheCacheLock} 钉住）。
 * 仍有一条<b>在锁内</b>的销毁：缓存自身淘汰（过期 / 容量挤出）的回调由 {@code FifoCache} 在其锁内
 * 同步触发，无法移出 —— 属性实现<b>不得</b>回调本类或 {@link UserManager}
 * （可重入不死锁，但会看到半关闭对象），详见 {@code mainserver/docs/lifecycle-and-concurrency.md} §四。
 *
 * <p>包内可见：调用方只有 {@link UserManager} 与它的用例。
 */
public final class OfflineUserCache {

    private final FifoCache<Long, UserImpl> cache;
    private final ReentrantLock cacheLock = new ReentrantLock();
    private final long expiredTimeMS;

    /**
     * @param cacheSize    容量上限（配置 {@code OfflineUserCacheSize}）；&le;0 表示不限制
     * @param expiredTimeMS 空闲过期时间（配置 {@code OfflineUserCacheExpiredTimeMS}）
     */
    public OfflineUserCache(int cacheSize, long expiredTimeMS) {
        this.cache = OfflineUserCacheLifecycle.create(cacheSize);
        this.expiredTimeMS = expiredTimeMS;
    }

    /**
     * 从缓存取一个可复用的用户。
     *
     * @param userId                 要取的用户
     * @param currentMachineLocation 本进程当前的机器位置
     * @param preMachineLocationInfo 该用户上次登录时的机器位置（来自登录参数）
     * @return 可复用的对象（已复位离线标志）；{@code null} 表示没有缓存或换了机器（换机器时对象已被销毁）
     */
    public UserImpl takeOut(Long userId, String currentMachineLocation, String preMachineLocationInfo) {
        UserImpl toDestroy = null;
        cacheLock.lock();
        try {
            UserImpl user = cache.get(userId);
            if (user == null) {
                return null;
            }
            // 先摘出缓存再判断：无论复用还是销毁，这个对象都不该再留在离线缓存里。
            cache.remove(userId);
            if (isSameMachine(currentMachineLocation, preMachineLocationInfo)) {
                user.checkOut4OfflineCache();
                return user;
            }
            // 换机器：属性与连接属于旧机器，带过去会指向错的库/节点。
            // 记下来出锁后再销毁 —— close() 会执行用户属性里的任意 AutoCloseable，
            // 放在锁内会让别的线程（putBack / prune / remove）在这段时间里排队；
            // 而对象此刻已从缓存摘除，锁外销毁不会与任何人竞争。
            toDestroy = user;
        } finally {
            cacheLock.unlock();
        }
        OfflineUserCacheLifecycle.destroyQuietly(toDestroy);
        return null;
    }

    /**
     * 放回缓存。
     *
     * <p>不可复用（被管理员踢过）的对象直接销毁而不是入缓存：否则下次登录会拿到一个
     * 「已被判定不能再用」的对象，而判断它的那段逻辑已经跑过了。
     */
    public void putBack(UserImpl user) {
        if (!user.isReusable()) {
            OfflineUserCacheLifecycle.destroyQuietly(user);
            return;
        }
        cacheLock.lock();
        try {
            // 先 prune 过期项，减少 FIFO 满时把有效对象挤出去的概率。
            cache.prune();
            user.checkIn4OfflineCache();
            cache.put(user.getIdKey(), user, expiredTimeMS);
        } finally {
            cacheLock.unlock();
        }
    }

    /** 只清理过期项；<b>不碰在线表</b>（在线用户没有空闲回收，见 lifecycle 文档 §一）。 */
    public void prune() {
        cacheLock.lock();
        try {
            cache.prune();
        } finally {
            cacheLock.unlock();
        }
    }

    public void remove(Collection<Long> userIds) {
        cacheLock.lock();
        try {
            for (Long userId : userIds) {
                cache.remove(userId);
            }
        } finally {
            cacheLock.unlock();
        }
    }

    public void removeProp(Collection<Long> userIds, UserPropKey userPropKey) {
        cacheLock.lock();
        try {
            for (long userId : userIds) {
                User user = cache.get(userId);
                if (user == null) {
                    continue;
                }
                user.deleteUserProp(userPropKey);
            }
        } finally {
            cacheLock.unlock();
        }
    }

    public void clear() {
        cacheLock.lock();
        try {
            cache.clear();
        } finally {
            cacheLock.unlock();
        }
    }

    public List<Long> ids() {
        return new ArrayList<Long>(cache.keys());
    }

    public int size() {
        return cache.size();
    }

    /**
     * 判断「这条缓存还能不能在本机复用」。
     *
     * <p>用 {@code equals} 而不是 {@code ==}：机器位置来自配置/登录参数，是字符串值而不是同一实例。
     * 任一为 {@code null} 时按「不同机器」处理（宁可销毁也不复用错对象）—— 这条要单独说，
     * 因为 {@code null.equals} 会 NPE，而 NPE 会把登录流程打断。
     */
    public static boolean isSameMachine(String currentMachineLocation, String preMachineLocationInfo) {
        return currentMachineLocation != null && currentMachineLocation.equals(preMachineLocationInfo);
    }
}
