package com.zyd.game.gameserver.db.shard;

import java.util.Objects;

/**
 * <b>一次路由的结果</b>：目标标识 + 该目标上的类型化仓储。
 *
 * <p><b>为什么要有它</b>：只返回仓储时，调用方拿到的对象看不出「这是哪个库」。
 * 出错时只能回头查路由表，或者从异常里反推库名。把目标标识与仓储绑在一起返回，
 * 调用方就能在错误消息、日志、返回值里直接带上目标 —— 排障时不需要再问一次「这条 SQL 去了哪」。
 *
 * <p><b>不负责取连接</b>：本类型只是两个已有值的组合，构造不触发建池；
 * 池由 {@link ShardedStore} 在第一次解析该目标时懒建。
 *
 * @param targetId 稳定目标标识（形如 {@code user_z7.user_item}）
 * @param store    该目标上的仓储（同一目标每次返回同一个实例）
 * @param <T>      仓储类型
 */
public record ShardHandle<T>(String targetId, T store) {

    public ShardHandle {
        Objects.requireNonNull(targetId, "targetId 不能为 null：没有它就无法回答「这条 SQL 去了哪」");
        Objects.requireNonNull(store, "store 不能为 null：路由成功却拿到空仓储，说明工厂写错了");
    }
}
