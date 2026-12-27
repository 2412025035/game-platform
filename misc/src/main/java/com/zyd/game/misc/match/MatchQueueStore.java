package com.zyd.game.misc.match;

import java.util.List;

/**
 * <b>跨服匹配队列（Redis ZSET）</b>：多游戏服共享的匹配意图集合。
 *
 * <p><b>为什么是 ZSET</b>：score = 入队时间，天然 FIFO；member 编码 {@code userId|zoneId|rating|enqueuedAtMs|roomType}；
 * 取消 = 按 {@code userId|} 前缀删除，凑桌 = 原子领取一桌。队列状态在 Redis，匹配器进程无状态、可随时重启。
 *
 * <p><b>作用域（{@code scope}）</b>：同一房型 / 评分桶的队列按键再按<b>战区组</b>隔离
 * （跨服模块传 {@code g<groupIndex>}；空串表示不分组，兼容单测与旧口径）。
 * 原因是凑桌只能在同组区服之间进行（房间按 {@code (purpose, zoneId)} 路由到同组单元），
 * 而快照有上限：不隔离时别的组的排队者可能占满快照窗口，让本组玩家永远凑不齐。
 *
 * <p><b>一致性边界</b>：{@link #claim} 是原子操作（Lua：成员全部存在才一起删）；
 * 多个匹配器同时选中同一桌时只有一个返回 {@code true}，输家重取快照即可。
 * 入队去重与取消同样原子（见 {@link #enqueue} / {@link #cancel}）。
 */
public interface MatchQueueStore {

    /**
     * 入队 / 覆盖一个玩家的匹配意图（原子：先删该 userId 的旧成员再写入，并刷新键 TTL）。
     *
     * @param scope  队列作用域（战区组，如 {@code g0}；空串 = 不分组）
     * @param intent 匹配意图（userId 为 member 身份，enqueuedAtMs 为 score）
     */
    void enqueue(String scope, MatchIntent intent);

    /**
     * 取消一个玩家的匹配（原子按 {@code userId|} 前缀删除；幂等：不在队列里也不报错）。
     *
     * @param scope 队列作用域
     */
    void cancel(String scope, String roomType, int ratingBucket, long userId);

    /**
     * 按入队时间升序取候选；不修改队列。
     *
     * @param scope 队列作用域
     * @param limit 最多取几条（防止一次拉太多）
     */
    List<StoredMatchIntent> snapshot(String scope, String roomType, int ratingBucket, int limit);

    /**
     * <b>原子领取</b>：给定这一桌的成员全部仍在队列里时把它们一起移除，并返回 {@code true}；
     * 只要有成员已被别的裁决者领走，就一个都不删并返回 {@code false}。
     *
     * @param scope 队列作用域
     * @param table 选中的一桌（成员必须来自 {@link #snapshot} 的同一桶）
     */
    boolean claim(String scope, String roomType, int ratingBucket, List<? extends MatchIntent> table);
}
