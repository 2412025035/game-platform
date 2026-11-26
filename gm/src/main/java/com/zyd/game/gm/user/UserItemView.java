package com.zyd.game.gm.user;

import java.util.List;

import com.zyd.game.misc.item.ItemType;

/**
 * GM 看到的用户物品快照（对外形状，与 RPC 载荷分开）。
 *
 * <p><b>为什么不直接把 RPC 的 {@code ItemSnapshotReply} 返回给浏览器</b>：
 * 那会让线格式与页面耦合 —— 改一次协议就改一次前端，而两者的兼容要求完全不同
 * （协议要两端同时上线，页面可以慢慢改）。这里做一次显式映射，代价是几行代码。
 *
 * <p><b>{@code source} 与 {@code readAtMs} 必须透出去</b>：看的人要能判断
 * 「这是什么时候的数据、从哪来的」。少了它们，GM 显示的库存被当成实时值时，
 * 没人能解释为什么和玩家看到的不一样。
 *
 * @param userId   目标用户
 * @param source   数据来源（{@code store} = 所有者进程读的持久化值）
 * @param readAtMs 读取时刻（毫秒时间戳）
 * @param rows     物品行；为空表示「没有物品行」，<b>不代表</b>用户不存在
 */
public record UserItemView(long userId, String source, long readAtMs, List<Row> rows) {

    public UserItemView {
        rows = rows == null ? List.of() : List.copyOf(rows);
    }

    /**
     * 一行物品。
     *
     * @param type     种类名（与 {@link ItemType#storageName()} 一致：{@code currency} / {@code prop}）
     * @param defineId 定义 id
     * @param amount   持有量
     */
    public record Row(String type, int defineId, long amount) {
    }
}
