package com.zyd.game.gameserver.user.cache;

import com.zyd.game.base.util.FifoCache;
import com.zyd.game.base.util.RemoveReason;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.user.UserImpl;
import com.zyd.game.gameserver.user.UserManager;

/**
 * 离线用户缓存的<b>建</b>与<b>弃</b>：把"缓存被淘汰时必须销毁 {@link UserImpl}"这件事收在一处。
 *
 * <h2>为什么必须有这个回调</h2>
 * 离线缓存的淘汰有两条路 —— 过期（{@link RemoveReason#EXPIRED}）与容量满挤出
 * （{@link RemoveReason#STRATEGY_WEED_OUT}），两条路走完都不会再有人碰那个 {@link UserImpl}。
 * 不在这里销毁，{@code UserPropKey} 里的对象与 {@code AutoCloseable} 资源就只能等
 * {@link UserImpl#finalize()} —— 那是不保证执行、也不保证及时的方式
 * （{@code UserImpl#finalize} 的 FIXME 说的正是"拿不到缓存废弃事件"这件事，本类就是那个事件）。
 *
 * <h2>为什么 {@link RemoveReason#MANUAL_REMOVE} 不销毁</h2>
 * 显式 {@code remove} 的调用方自己决定后续：{@link UserManager#takeOfflineUser} 就是
 * "先 remove 再复用"（机器一致时把对象还给登录流程），在那里销毁会把<b>即将复用</b>的对象关掉。
 * GM 的 {@code remove_offline_user} / 清空缓存同样走 MANUAL_REMOVE，它们只是把对象从缓存里摘掉
 * （行为与引入本类之前一致；要连带销毁需要另外决定）。
 *
 * <h2>回调触发时机（自有 {@code FifoCache}）</h2>
 * {@code get} 命中过期项、{@code prune}、{@code put} 触发挤出、{@code remove}/{@code clear}。
 * 前三条都是缓存<b>自己</b>丢弃对象，所以"在回调里销毁"与"对象已无人使用"等价。
 * 触发时对象已经从索引里摘掉；回调在缓存锁内执行（{@code ReentrantLock} 可重入），
 * 所以销毁不需要额外加锁 —— {@code UserImpl.close()} 也不碰这个缓存。
 *
 * <h2>为什么单独一个类，而不是写在 {@link UserManager} 的构造里</h2>
 * {@code UserManager} 是进程单例，它的类初始化会去读配置 ——
 * 用例一旦引用 {@code UserManager} 就会连带把整条配置链拉起来（未初始化时直接 NPE）。
 * 把这段<b>零外部依赖</b>的逻辑独立出来，用例才能构造同一条链路并断言「淘汰即销毁」。
 * <p>
 * 包内可见：调用方只有 {@code UserManager} 与它的用例。
 */
public final class OfflineUserCacheLifecycle {

	private OfflineUserCacheLifecycle() {
	}

	/**
	 * 建离线用户缓存，并挂上"被淘汰即销毁"的回调。
	 *
	 * @param cacheSize 容量上限（= 配置 {@code OfflineUserCacheSize}）；&le;0 表示不限制
	 * @return 已接好回调的缓存；调用方负责 {@code put}/{@code get}/{@code prune}/{@code remove} 时的同步
	 */
	static FifoCache<Long, UserImpl> create(int cacheSize) {
		FifoCache<Long, UserImpl> cache = new FifoCache<>(cacheSize);
		cache.setRemoveCallback((userId, user, reason) -> {
			if (reason == RemoveReason.EXPIRED || reason == RemoveReason.STRATEGY_WEED_OUT) {
				destroyQuietly(user);
			}
		});
		return cache;
	}

	/**
	 * <b>唯一的销毁出口</b>：释放该用户的全部属性（{@code AutoCloseable} 会被 close）。
	 * <p>
	 * 调用点有三处：缓存淘汰回调（过期 / 容量挤出）、{@link UserManager#takeOfflineUser} 的
	 * "换机器不复用"分支、{@link UserManager#putBackOfflineUser} 的"不可复用"分支。
	 * <p>
	 * 为什么不抛异常：淘汰回调里抛出会被缓存吞掉（等于没销毁且没有日志）；
	 * 另外两处在登录/登出路径上，抛出会把业务流程带崩。所以这里吞掉并记日志，日志带 user 便于定位。
	 * <p>
	 * 注意：重复调用是安全的（属性已被移除，第二次什么也不做），
	 * 但正常路径下不会重复 —— 对象一旦被销毁就从缓存里摘掉了。
	 */
	static void destroyQuietly(UserImpl user) {
		try {
			user.close();
		} catch (Throwable t) {
			MainLogger.defaultLog.error("<OfflineUserCacheLifecycle> destroy user occur error! user={}", user, t);
		}
	}
}
