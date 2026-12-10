package com.zyd.game.gameserver.db.shard;

import java.util.List;

import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>分片路由的最小公共面</b>：分片键 → 稳定目标标识 → 该目标的数据层。
 *
 * <h2>为什么把「键」统一成 {@code long}</h2>
 * 玩家 id、区服 id、账号 id 都能无损放进 {@code long}。用同一个接口之后，
 * {@link ShardedStore} 的「按目标缓存 + 目标标记执行器」只写一份，
 * 不必为每种键再抄一个 {@code XxxShardedStore}。键的语义由实现负责解释：
 * {@link UserShardRouter} 是玩家 id，{@code ZoneShardRouter} 是区服 id。
 *
 * <h2>目标标识必须稳定</h2>
 * 同一个键必须永远解析到同一个目标；否则批量写无法按目标聚合，
 * 更糟的是「读 A 库、写 B 库」，而两边日志都正常。目标标识的形态由实现决定
 * （生产为 {@code user_z7.user_item} / {@code zone_u18.user_rank}）。
 *
 * <h2>失败语义</h2>
 * 解析不到目标、目标没有数据层，一律抛并带上分片键与目标 ——
 * <b>绝不回落到默认库</b>。回落会让「查错服」变成静默的错数据（库存在、SQL 成功，
 * 只是那些行属于另一个分片）。
 *
 * <p><b>并发</b>：实现必须线程安全 —— 路由在用户上下文与刷库线程上并发调用。
 */
public interface ShardRouter {

    /**
     * 分片键落在哪个目标（库 + 表）。
     *
     * @param shardKey 分片键（玩家 id / 区服 id / 账号 id，语义由实现决定）
     * @return 稳定目标标识；不能为 {@code null}
     * @throws IllegalStateException 键合法但对应目标未登记（路由表少一项 / 分片库没配）
     */
    String targetOf(long shardKey);

    /**
     * 取该目标的数据层。
     *
     * @param targetId {@link #targetOf(long)} 的返回值
     * @return 指向该目标的 {@link SqlExecutor}；同一标识必须每次返回同一个连接来源
     * @throws IllegalStateException 标识不认识（路由表少了一项 / 分片库没配）
     */
    SqlExecutor databaseFor(String targetId);

    /**
     * 某个分片键的数据层：{@link #databaseFor(String)} 与 {@link #targetOf(long)} 的组合。
     *
     * @param shardKey 分片键
     * @return 该键所在目标的数据层
     */
    default SqlExecutor databaseOf(long shardKey) {
        return databaseFor(targetOf(shardKey));
    }

    /**
     * 「默认目标」：建表、全表操作这类没有具体分片键的动作使用。
     *
     * <p>默认实现直接抛：不是每种分片都有「默认库」（按玩家/区服分片时没有天然默认值）。
     * 有默认库的实现（单库、库组）覆盖它；调用方拿到
     * {@link UnsupportedOperationException} 时应当显式指定一个目标，而不是猜一个。
     *
     * @return 默认目标标识
     * @throws UnsupportedOperationException 该路由没有默认目标
     */
    default String defaultTargetId() {
        throw new UnsupportedOperationException("这个分片路由没有「默认目标」："
                + getClass().getSimpleName() + "。建表/全表操作必须显式指定目标");
    }

    /**
     * 全部目标（去重、稳定顺序）。
     *
     * <p><b>用途</b>：建表这类「每个分片都要有一次」的动作。默认实现只返回
     * {@link #defaultTargetId()} —— 对单库路由已经够用；多分片路由必须覆盖，
     * 否则建表只会落在第一个分片，运行期在别的分片上表现为「表不存在」。
     *
     * <p><b>代价</b>：实现可能触发全部连接池的创建（{@code DbGroup#getDbs()} 就是这样）。
     * 所以它只适合启动期/运维动作，不要放进每请求路径。
     *
     * @return 全部目标标识；没有目标时为空列表
     */
    default List<String> allTargetIds() {
        return List.of(defaultTargetId());
    }
}
