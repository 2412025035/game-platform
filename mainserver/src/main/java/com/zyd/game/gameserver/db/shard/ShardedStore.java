package com.zyd.game.gameserver.db.shard;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;

import org.slf4j.Logger;

import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>按用户取类型化仓储的公共适配器</b>：{@code userId → 目标标识 → 该目标的仓储}。
 *
 * <h2>为什么要有它</h2>
 * 每张分片表都要重复同一段逻辑：解析 {@code targetOf(userId)}、按目标缓存仓储、
 * 把 {@code databaseFor(target)} 交给仓储构造函数。邮件、物品、命令记录各抄一遍的结果是
 * 「缓存键」与「失败语义」在三处各自演进 —— 某一处按用户缓存就会变成无上限的 map。
 * 本类把这套策略收成一份，模块只提供「目标标识 + 执行器 → 仓储」的工厂。
 *
 * <h2>缓存单位是「目标」，不是「用户」</h2>
 * 生产路由（{@link ZoneUserShardRouter}）的目标是 {@code user_z<区号>.<表>}，
 * 所以缓存条目数 = 区数（几十到几百），与玩家数无关。这是本类可以缓存的前提。
 * 若某个路由把 userId 编进了目标标识，缓存就会按用户增长 —— 到
 * {@link #TARGET_WARN_THRESHOLD} 个时打一条 WARN 点名这个前提，
 * 而不是静默吃内存。真正的判据是：<b>同一分片的所有用户必须解析到同一个目标</b>。
 *
 * <h2>怎么知道一条 SQL 去了哪</h2>
 * 交给工厂的执行器是 {@link TargetedSqlExecutor} 包装过的：
 * <ul>
 *   <li>DEBUG 日志形如 {@code <shard user_z7.user_item> query SELECT ...}；</li>
 *   <li>失败时 WARN 同一条目标 + SQL + 原因，异常原样抛出；</li>
 *   <li>{@link #targetOf(long)} 与 {@link #handleOf(long)} 可以直接问，不必等日志。</li>
 * </ul>
 *
 * <h2>没有「只返回仓储」的按用户入口</h2>
 * 本类不提供 {@code of(userId)} 这种便利方法。只返回仓储时，调用点看不出这条 SQL
 * 会落到哪个目标 —— 而这正是分片代码最难排查的地方。按用户取仓储只有一条路：
 * {@link #handleOf(long)}（目标 + 仓储），需要单独问目标时用 {@link #targetOf(long)}。
 *
 * <p><b>并发</b>：缓存用 {@link ConcurrentHashMap}；同一目标并发首次访问只构造一次，
 * 构造失败不缓存（下一次访问会重新尝试，而不是永久记住一个空槽）。
 *
 * @param <T> 该目标的仓储类型
 */
public final class ShardedStore<T> {

    private static final Logger log = MainLogger.defaultLog;

    /**
     * 缓存目标数达到它时提醒一次。
     *
     * <p>取值理由：正常部署的区数是几十到几百；4096 已经远超「区级分片」的量级，
     * 到这个数通常意味着目标标识里混进了 userId 或时间戳。只告警不抛异常 ——
     * 大区合并后确实可能出现上千个库，硬上限会让合法部署起不来。
     */
    static final int TARGET_WARN_THRESHOLD = 4096;

    private final ShardRouter router;

    private final BiFunction<String, SqlExecutor, T> factory;

    private final ConcurrentHashMap<String, T> byTarget = new ConcurrentHashMap<String, T>();

    private final AtomicBoolean warnedAboutGrowth = new AtomicBoolean();

    /**
     * @param router  分片路由（不能为 {@code null}）
     * @param factory 目标标识 + 带目标标记的执行器 → 该目标的仓储（不能返回 {@code null}）
     */
    public ShardedStore(ShardRouter router, BiFunction<String, SqlExecutor, T> factory) {
        this.router = Objects.requireNonNull(router, "router 不能为 null");
        this.factory = Objects.requireNonNull(factory, "factory 不能为 null");
    }

    /**
     * 某个目标标识的仓储（批量写按目标聚合时用）。
     *
     * @throws IllegalStateException 目标为空、或路由解析不到数据层
     */
    public T forTarget(String targetId) {
        if (targetId == null || targetId.isBlank()) {
            throw new IllegalArgumentException("<ShardedStore> 目标标识为空：没有它无法选择分片");
        }
        T cached = byTarget.get(targetId);
        if (cached != null) {
            return cached;
        }
        T created = byTarget.computeIfAbsent(targetId, id -> {
            SqlExecutor executor = router.databaseFor(id);
            if (executor == null) {
                throw new IllegalStateException("<ShardedStore> 目标没有对应的数据层：" + id
                        + "（路由表少了一项，或该分片的连接池没建）");
            }
            T store = factory.apply(id, new TargetedSqlExecutor(id, executor));
            if (store == null) {
                throw new IllegalStateException("<ShardedStore> 工厂没有为该目标造出仓储：" + id);
            }
            return store;
        });
        warnIfGrowing();
        return created;
    }

    /** 某个分片键的目标标识（诊断用：不构造仓储、不建池）。 */
    public String targetOf(long shardKey) {
        return router.targetOf(shardKey);
    }

    /**
     * 某个用户的路由结果：目标标识 + 该目标的仓储（第一次访问该目标时构造）。
     *
     * <p>这是按分片键取仓储的<b>唯一</b>入口。返回 handle 而不是裸仓储，是为了让调用点
     * 手里始终有 {@link ShardHandle#targetId()} —— 写错误消息、打日志、排查「这条 SQL
     * 去了哪」时不需要再回头查一次路由表。
     */
    public ShardHandle<T> handleOf(long shardKey) {
        String targetId = router.targetOf(shardKey);
        return new ShardHandle<T>(targetId, forTarget(targetId));
    }

    /** 已缓存的目标数（诊断用）。 */
    public int cachedTargetCount() {
        return byTarget.size();
    }

    private void warnIfGrowing() {
        if (byTarget.size() >= TARGET_WARN_THRESHOLD && warnedAboutGrowth.compareAndSet(false, true)) {
            log.warn("<ShardedStore> 已缓存 {} 个分片目标（阈值 {}）：检查 router 是否把 userId 编进了 targetId ——"
                    + " 那会让缓存变成按用户增长。路由前提是「同一分片的所有用户解析到同一个目标」。",
                    byTarget.size(), TARGET_WARN_THRESHOLD);
        }
    }

    @Override
    public String toString() {
        return "ShardedStore[" + router + " targets=" + byTarget.size() + "]";
    }
}
