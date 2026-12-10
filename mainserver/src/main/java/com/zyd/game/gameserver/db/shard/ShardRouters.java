package com.zyd.game.gameserver.db.shard;

import java.util.Objects;
import java.util.function.Supplier;

import com.zyd.game.gameserver.db.DbNames;
import com.zyd.game.gameserver.db.runtime.DbManager;
import com.zyd.game.gameserver.zone.config.UserDbRouteTable;

/**
 * <b>分片路由的唯一装配点</b>：把「路由表来源 + 执行器来源 + 表名」收成一次调用。
 *
 * <h2>为什么需要它</h2>
 * 每个用到分片表的类都要写一遍
 * {@code new RouteTableUserShardCatalog(ZoneService.instance::getUserDbRouteTable,
 * DbManager.getInstance()::asSqlExecutor, "Xxx")}。这类重复的危险不在啰嗦，而在<b>漂移</b>：
 * 某处写成 {@code getDb(...)} 而不是 {@code asSqlExecutor(...)}，就多一个连接池；
 * 某处把表名写错，批量聚合的边界就错了（同库不同表被合成一条语句）。
 * 装配只写在这里，调用点只给表名。
 *
 * <h2>为什么这里不直接引用 {@code ZoneService}</h2>
 * {@code zone.ZoneService} 已经 import 了 {@code db.DbNames}（package {@code zone} → {@code db}）。
 * 本类若反过来 import {@code zone.ZoneService}，两个包就形成双向依赖。所以路由表来源由调用方
 * 以 {@link Supplier} 传入（生产就是 {@code ZoneService.instance::getUserDbRouteTable}）——
 * 依赖方向保持单向，调用点的表达式也只差一个方法引用。
 *
 * <h2>为什么不缓存</h2>
 * 每次现建：路由对象只持有 Supplier / 函数 / 表名，构造成本可忽略；
 * 而路由表与拓扑是<b>整份替换</b>的热更模型，缓存对象会挡住新表。
 *
 * <p><b>并发</b>：纯静态工厂，无状态。
 */
public final class ShardRouters {

    private ShardRouters() {
    }

    /**
     * 玩家分片表的路由（{@code user_z<originZoneId>.<table>}）。
     *
     * @param routeTable 当前玩家库路由表的来源（生产传 {@code ZoneService.instance::getUserDbRouteTable}）
     * @param tableName  表名（写进目标标识）
     */
    public static UserShardCatalog userCatalog(Supplier<UserDbRouteTable> routeTable, String tableName) {
        return new RouteTableUserShardCatalog(
                Objects.requireNonNull(routeTable, "routeTable 不能为 null"),
                DbManager.getInstance()::asSqlExecutor,
                tableName);
    }

    /**
     * 库组分片表的路由（{@code account} / {@code config} / {@code warzone} 这类仍由
     * {@code DbGroup} 选库的表）。
     *
     * <p><b>区服路由不在这里</b>：{@code ZoneShardRouter} 属于 {@code zone.storage}，
     * 而它实现的是本包的 {@link ShardRouter} —— 放在这里会形成包环。
     * 区服表请用 {@code ZoneShardRouter.of(zoneService::getTopologySnapshot, tableName)}。
     *
     * @param groupName 库组名（{@link DbNames} 里的常量）
     * @param tableName 表名（写进目标标识）
     */
    public static ShardRouter dbGroupRouter(String groupName, String tableName) {
        DbManager manager = DbManager.getInstance();
        return new DbGroupShardRouter(manager.getDbGroup(groupName), manager::getDb, tableName);
    }

    /** 账号分片表的路由（{@link DbNames#ACCOUNT} 库组）。 */
    public static ShardRouter accountRouter(String tableName) {
        return dbGroupRouter(DbNames.ACCOUNT, tableName);
    }
}
