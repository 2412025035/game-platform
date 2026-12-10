package com.zyd.game.gameserver.db.shard;

import java.util.Objects;
import java.util.function.Function;

import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>用两个函数表达的路由</b>：{@code 分片键 → 目标标识}、{@code 目标标识 → SqlExecutor}。
 *
 * <h2>为什么用函数而不是内置一套分片算法</h2>
 * 分片规则属于<b>部署</b>，不属于仓储。把两个动作各包成一个函数，仓储就只认识「标识」与
 * 「一个 SqlExecutor」，不需要知道「按区号前缀」还是「按 id 段哈希」—— 换算法只换构造参数。
 *
 * <p><b>生产接法</b>：新模型用 {@link ZoneUserShardRouter}（它把「区号前缀 → 玩家库」与
 * 「{@code DbManager::asSqlExecutor}」都封装好了）；仍由库组选库的表用
 * {@code DbGroupShardRouter}。需要自定义算法时才用本类。
 *
 * <p><b>失败语义</b>：两个函数抛什么就上抛什么；{@link #databaseFor(String)} 拿到
 * {@code null} 时抛 {@link IllegalStateException} 并指名标识 —— 返回 null 会把失败点推到
 * 一次莫名其妙的 {@code NullPointerException} 上。
 *
 * <p><b>并发</b>：不可变（只持有两个函数），线程安全的前提是这两个函数本身线程安全。
 */
public final class FunctionUserShardRouter implements UserShardRouter {

    private final Function<Long, String> targetSelector;
    private final Function<String, SqlExecutor> databaseLookup;

    /**
     * @param targetSelector 分片键 → 目标标识（不能返回 null/空白）
     * @param databaseLookup 目标标识 → 数据层（不能返回 null）
     */
    public FunctionUserShardRouter(Function<Long, String> targetSelector,
                                   Function<String, SqlExecutor> databaseLookup) {
        this.targetSelector = Objects.requireNonNull(targetSelector, "targetSelector 不能为 null");
        this.databaseLookup = Objects.requireNonNull(databaseLookup, "databaseLookup 不能为 null");
    }

    @Override
    public String targetOf(long userId) {
        String target = targetSelector.apply(userId);
        if (target == null || target.isBlank()) {
            throw new IllegalStateException("<FunctionUserShardRouter> 分片键解析出空目标：userId=" + userId
                    + "（路由函数写错了会让整批行落进一个不存在的目标）");
        }
        return target;
    }

    @Override
    public SqlExecutor databaseFor(String targetId) {
        SqlExecutor jdbc = databaseLookup.apply(targetId);
        if (jdbc == null) {
            throw new IllegalStateException("<FunctionUserShardRouter> 目标没有对应的数据层：" + targetId
                    + "（路由表少了一项，或该分片的连接池没建）");
        }
        return jdbc;
    }
}
