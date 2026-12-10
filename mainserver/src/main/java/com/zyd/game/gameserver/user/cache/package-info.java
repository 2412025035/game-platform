/**
 * <b>用户缓存（在线注册表 / 离线对象缓存 / 测试账号解析）</b>：从 {@code user} 包拆出来的第三个叶子功能。
 *
 * <p><b>职责</b>：
 * <ul>
 *   <li>{@code OnlineUserRegistry}：在线用户注册表（{@code userId -> UserImpl}），
 *       负责 {@code register} / {@code get} / {@code unregister} / {@code snapshot}。</li>
 *   <li>{@code OfflineUserCache}：离线用户对象缓存（容量 + TTL），
 *       决定「同一台机器再登录时能不能复用那个对象」。</li>
 *   <li>{@code OfflineUserCacheLifecycle}：{@code OfflineUserCache} 的<b>唯一销毁出口</b>
 *       （{@code setRemoveCallback}）。淘汰有三条路，语义不同：{@code EXPIRED} /
 *       {@code STRATEGY_WEED_OUT} 由缓存自己丢弃、必须在这里销毁；{@code MANUAL_REMOVE}
 *       常常是「先 remove 再复用」，<b>不能</b>一律销毁。</li>
 *   <li>{@code UserOfflineCacheCheckManager}：周期作业，定期 {@code prune()} 掉过期项。</li>
 *   <li>{@code TestAccountResolveCache}：测试账号 → accountId / userId 的单飞解析
 *       （同一个 key 并发只解析一次，避免建号路径 check-then-act 建出重复账号）。</li>
 * </ul>
 *
 * <p><b>为什么能单独成包（A 方案：直接公开核心成员）</b>：调用方是 {@code UserManager}
 * （{@code takeOfflineUser} / {@code prune} / {@code putBack} / 各类 {@code remove}）、
 * {@code UserModuleLifecycle}（起停周期作业）、{@code UserLoginParam4Test}（测试账号解析）；
 * 反向依赖只有 {@code UserImpl}（{@code AutoCloseable} 的销毁路径）。为让编译通过，
 * 把五个类型本身与其被跨包用到的成员改成 {@code public}，其余成员保持包内可见 ——
 * 公开面按「调用方真的用到」给，不按「看起来整齐」给。
 *
 * <p><b>边界</b>：本包<b>不管「什么时候该下线/该落库」</b>（那是 {@code UserHandler} 与
 * {@code record} 包的事），只管「对象放在哪、什么时候销毁」。销毁一律走
 * {@code OfflineUserCacheLifecycle}，不要在别处直接调 {@code UserImpl#close()}。
 *
 * <p><b>并发</b>：{@code OnlineUserRegistry} 用 {@code ConcurrentHashMap}（{@code register}
 * 靠 {@code putIfAbsent} 保证同一 userId 只登一次）；{@code OfflineUserCache} 的底层是
 * 自有的 {@code com.zyd.game.base.util.FifoCache}（FIFO + 逐元素超时），
 * 淘汰回调在缓存的 {@code ReentrantLock} 内执行（调用方另外还在 {@code synchronized (cache)} 内）；
 * {@code TestAccountResolveCache} 用 {@code ConcurrentHashMap} + {@code computeIfAbsent} 做单飞。
 * <b>不要</b>把这些换成 {@code HashMap} 再在外面加锁 —— 登录路径是热路径，
 * 一把全局锁会把「不同账号登录」也串起来。
 *
 * <p><b>可丢 / 不可丢</b>：在线注册表与离线缓存都是<b>可丢</b>（丢了等于这批人重新登录），
 * 但「丢了不销毁」会泄漏连接与属性，所以销毁回调必须挂；{@code TestAccountResolveCache}
 * 是纯缓存，可随时 {@code clear()}，丢了只是多查一次库。
 */
package com.zyd.game.gameserver.user.cache;
