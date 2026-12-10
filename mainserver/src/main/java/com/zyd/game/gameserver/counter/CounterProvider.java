package com.zyd.game.gameserver.counter;

import com.zyd.game.gameserver.db.DbNames;
import com.zyd.game.gameserver.db.shard.ShardRouter;
import com.zyd.game.gameserver.db.shard.ShardRouters;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.gameserver.zone.storage.ZoneShardRouter;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * <b>计数器的取用入口</b>：按名字拿一个 {@link Counter}，<b>用到才建</b>。
 *
 * <h2>为什么按库分开</h2>
 * 计数的「主键」是业务 id：账号计数按 {@code AccountId}、用户计数按 {@code UserId}、
 * 区服计数按 {@code ZoneId}。它们落在各自的库组里（库组决定分库规则），
 * 所以「计数器」不是一个，而是每库组一个。
 *
 * <h2>为什么惰性、且不再挂在启动链上</h2>
 * 早先 {@code initial()} 在启动链里把 5 个计数器登记到一个外部管理器上，
 * 而 {@code AccountDAO} 这类调用方在<b>类初始化</b>时就会取计数器 ——
 * 谁先谁后取决于类加载顺序，是典型的「有时能跑」的隐患。现在改成首次取用时建，
 * 顺序问题消失，启动链也少一步。
 *
 * <h2>没有 Redis 计数器</h2>
 * 原先还登记了一个 {@code RedisCounter_*}，但<b>全仓零调用方</b>（只有 getter 自己）。
 * 删掉它是「删没人用的东西」，不是「删能力」：需要缓存计数时按同一套
 * {@link Counter} 端口再写一个实现即可。
 *
 * <p><b>并发</b>：{@link ConcurrentHashMap#computeIfAbsent} 保证同名只建一次；
 * {@link DbCounter} 无共享可变状态。
 */
public final class CounterProvider {

    /** 计数器名 → {库组名, 表名, 主键列名}。加计数器只改这里。 */
    private static final Map<String, String[]> REGISTRY = Map.of(
            "account", new String[]{"account", "C_AccountCounter", "AccountId"},
            "user", new String[]{DbNames.USER, "C_UserCounter", "UserId"},
            "zone", new String[]{DbNames.ZONE, "C_ZoneCounter", "ZoneId"},
            "config", new String[]{DbNames.CONFIG, "C_Counter", "Id"},
            "warzone", new String[]{"warzone", "C_WarZoneCounter", "WarZoneId"});

    private static final CounterProvider INSTANCE = new CounterProvider();

    private final Map<String, Counter> counters = new ConcurrentHashMap<String, Counter>();

    private CounterProvider() {
    }

    public static CounterProvider instance() {
        return INSTANCE;
    }

    /**
     * 取一个计数器（首次调用时创建）。
     *
     * @param name {@code account} / {@code user} / {@code zone} / {@code config} / {@code warzone}
     * @throws IllegalArgumentException 名字未登记
     * @throws IllegalStateException    数据库还没就绪（{@code DbManager} 未初始化）
     */
    public Counter get(String name) {
        String[] conf = REGISTRY.get(name);
        if (conf == null) {
            throw new IllegalArgumentException("<CounterProvider> 未登记的计数器：" + name
                    + "（已登记：" + REGISTRY.keySet() + "）");
        }
        return counters.computeIfAbsent(name, n -> new DbCounter(n,
                routerFor(n, conf[0], conf[1]), conf[1], conf[2]));
    }

    /**
     * 计数器的分片路由：user / zone 用与业务表同源的路由，其余仍走库组。
     *
     * <p>为什么 user / zone 不用 {@code DbGroup}：玩家库与区服库的新模型路由分别是
     * {@code UserDbRouteTable} 与 {@code ZoneTopologySnapshot}，与 {@code DbGroup} 的算法
     * 是两套说法。计数器必须和它统计的业务数据落在同一分片，否则「计数在 A 库、数据在 B 库」。
     */
    private static ShardRouter routerFor(String name, String groupName, String tableName) {
        if ("user".equals(name)) {
            return ShardRouters.userCatalog(ZoneService.instance::getUserDbRouteTable, tableName);
        }
        if ("zone".equals(name)) {
            return ZoneShardRouter.of(ZoneService.instance::getTopologySnapshot, tableName);
        }
        return ShardRouters.dbGroupRouter(groupName, tableName);
    }

    /** 账号库计数器（主键 {@code AccountId}）。 */
    public Counter getAccountDbCounter() {
        return get("account");
    }

    /** 用户库计数器（主键 {@code UserId}）。 */
    public Counter getUserDbCounter() {
        return get("user");
    }

    /** 区服库计数器（主键 {@code ZoneId}）。 */
    public Counter getZoneDbCounter() {
        return get("zone");
    }

    /** 配置库计数器（主键固定 0，用于全服共享的计数）。 */
    public Counter getConfigDbCounter() {
        return get("config");
    }

    /** 战区库计数器（主键 {@code WarZoneId}）。 */
    public Counter getWarZoneDbCounter() {
        return get("warzone");
    }
}
