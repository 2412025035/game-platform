package com.zyd.game.gameserver.db.shard;

import java.util.Objects;

import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>单库单表的默认路由</b>：任何用户都落在同一个目标。
 *
 * <p><b>为什么需要它而不是让仓储直接持有 {@link SqlExecutor}</b>：单库部署（只配一个 {@code url}）
 * 仍然要显式表达「这是一个路由决定」—— 分库分表那天只需要换掉这个实现，仓储代码一行不用改。
 * 如果仓储直接持有 {@link SqlExecutor}，「单库」这个前提就藏进了构造函数，换分片时要改的地方
 * 从 1 处变成 N 处（读 / 增减 / 批量落库 / 判重各自要记得换成按分片取库）。
 *
 * <p><b>并发</b>：不可变，线程安全。
 */
public final class SingleUserShardRouter implements UserShardRouter {

    private final SqlExecutor jdbc;
    private final String targetId;

    /**
     * @param jdbc     该目标的数据层（{@link SqlExecutor}；{@code Jdbc} 是它的实现之一）
     * @param targetId 目标标识（只用于日志与批量聚合，建议形如 {@code item.user_item}）
     */
    public SingleUserShardRouter(SqlExecutor jdbc, String targetId) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc 不能为 null");
        if (targetId == null || targetId.isBlank()) {
            throw new IllegalArgumentException("targetId 不能为空：它是批量落库的聚合键");
        }
        this.targetId = targetId;
    }

    @Override
    public String targetOf(long userId) {
        return targetId;
    }

    @Override
    public SqlExecutor databaseFor(String targetId) {
        if (!this.targetId.equals(targetId)) {
            throw new IllegalStateException("<SingleUserShardRouter> 不认识的目标标识：" + targetId
                    + "（本部署只登记了一个目标 " + this.targetId + "；"
                    + "分库分表要用 FunctionUserShardRouter / ZoneUserShardRouter 或自己的实现）");
        }
        return jdbc;
    }

    @Override
    public String toString() {
        return "SingleUserShardRouter[" + targetId + "]";
    }
}
