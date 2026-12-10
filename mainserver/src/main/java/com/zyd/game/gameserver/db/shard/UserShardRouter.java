package com.zyd.game.gameserver.db.shard;

import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>玩家资产的分片路由</b>：把「用户 id」映射到「目标标识」，再把目标标识映射到该目标的数据层。
 *
 * <h2>为什么抽成一个接口</h2>
 * 刷库的多个动作（读 / 单条增减 / 批量落库 / 判重查询）都必须落在<b>同一个分片</b>上 ——
 * 否则「读 A 库、写 B 库」会让余额看起来凭空变化，而且两边日志都正常。
 * 把「目标怎么算」与「目标怎么取连接」收成一个接口，是为了让所有动作<b>共用同一个判断</b>，
 * 而不是各写一遍分片键算法。
 *
 * <h2>目标标识是不得字符串拼错的</h2>
 * 标识只要<b>稳定</b>即可（同一个 userId 必须永远解析到同一个目标），
 * 具体形式（{@code "user_z7.user_item"}、{@code "db12.user_item"}）由实现决定。
 * {@code ShardedBatchWriter} 用它做「同库同表合成一条语句」的聚合键 —— 标识不稳定会让
 * 本来能合成一条的语句被拆成多条（性能问题），甚至写错库（正确性问题）。
 *
 * <h2>实现家族</h2>
 * 见 {@code package-info}。新模型的生产主力是 {@link ZoneUserShardRouter}。
 *
 * <h2>怎么知道一条 SQL 落到了哪个库</h2>
 * <ul>
 *   <li>代码里：{@link #targetOf(long)} 给目标标识，{@link #databaseOf(long)} 一步拿到数据层；</li>
 *   <li>运行期：仓储经 {@link ShardedStore} 构造时，数据层会被 {@link TargetedSqlExecutor}
 *       包一层 —— DEBUG 日志形如 {@code <shard user_z7.user_item> query SELECT ...}，
 *       失败时 WARN 同一条目标 + SQL；</li>
 *   <li>错误消息：需要把目标写进异常时用 {@link ShardedStore#handleOf(long)}，
 *       它会返回 {@link ShardHandle}（目标 + 仓储）。</li>
 * </ul>
 *
 * <p><b>并发</b>：实现必须线程安全 —— 刷库在调度线程、读写在各用户上下文里并发调用。
 */
public interface UserShardRouter extends ShardRouter {

    /**
     * 某个用户落在哪个目标（库+表）。
     *
     * @param userId 用户 id
     * @return 稳定的目标标识；不能为 {@code null}
     */
    @Override
    String targetOf(long userId);

    /**
     * 取该目标的数据层。
     *
     * @param targetId {@link #targetOf(long)} 的返回值
     * @return 指向该目标的 {@link SqlExecutor}；同一标识必须每次返回同一个连接来源
     * @throws IllegalStateException 标识不认识（路由表少了一项 / 分片库没配）
     */
    @Override
    SqlExecutor databaseFor(String targetId);

    /**
     * 某个用户的数据层：{@link #databaseFor(String)} 与 {@link #targetOf(long)} 的组合。
     *
     * <p><b>为什么要有这个默认方法</b>：调用点原本写成
     * {@code databaseFor(targetOf(userId))}，两步之间没有任何东西提醒读者
     * 「这里换了一个库」。收成一步之后，调用点读起来就是「按用户取数据层」，
     * 而分片语义仍由实现决定（不引入第二套算法）。
     *
     * @param userId 用户 id
     * @return 该用户所在目标的数据层
     * @throws IllegalStateException 路由表少了一项、或该分片的连接池没建
     */
    @Override
    default SqlExecutor databaseOf(long userId) {
        return databaseFor(targetOf(userId));
    }
}
