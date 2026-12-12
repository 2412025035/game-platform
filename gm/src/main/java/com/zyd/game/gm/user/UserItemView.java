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
 * @param userId        目标用户
 * @param source        数据来源（{@code owner} = 所有者一致内存快照；{@code store} = 兼容仓储读取）
 * @param readAtMs      读取时刻（毫秒时间戳）
 * @param revision      当前进程内缓存版本；null = 来源不提供。不是跨重启持久化修订号
 * @param revisionScope 修订口径（当前为 {@code cache}）；null = 无版本
 * @param online        查询时是否在线；null = 未提供
 * @param userExists    userdata 是否存在；null = 未查询/无法判定。为空不等于 false
 * @param rows          物品行；为空表示「没有物品行」，是否存在看 {@code userExists}
 */
public record UserItemView(long userId, String source, long readAtMs, Long revision,
                           String revisionScope, Boolean online, Boolean userExists,
                           List<Row> rows) {

    /** 兼容旧构造/测试：新增目录与版本字段均未知。 */
    public UserItemView(long userId, String source, long readAtMs, List<Row> rows) {
        this(userId, source, readAtMs, null, null, null, null, rows);
    }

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
