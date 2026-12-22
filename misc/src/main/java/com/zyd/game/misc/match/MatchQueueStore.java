package com.zyd.game.misc.match;

import java.util.List;

/**
 * <b>跨服匹配队列（Redis ZSET）</b>：多游戏服共享的匹配意图集合。
 *
 * <p><b>为什么是 ZSET</b>：score = 入队时间，天然 FIFO；member = userId（同一玩家重复入队覆盖旧意图），
 * 取消 = ZREM，凑桌 = ZRANGE 后交给纯计算的 {@link Matchmaker} 裁决。
 * 队列状态在 Redis，匹配器进程无状态、可随时重启。
 *
 * <p><b>分桶</b>：每个 (房型, 评分区间) 一个 key，避免不同房型 / 分段的玩家互相阻塞。
 * 评分区间宽度由调用方传入（例如 300 分一桶）；桶边界也要参与凑桌窗口判定，
 * 所以跨桶的玩家不会同桌（这是可接受的简化：先在本桶凑，凑不齐继续等）。
 *
 * <p><b>一致性边界</b>：出队（ZREM）与凑桌裁决不是原子事务。若两个裁决者同时读到同一批候选，
 * 可能都把自己选中的成员 ZREM —— 用 Lua 做「读 + 删」的原子化是后续加固项；
 * 当前部署下凑桌裁决只在单个匹配器 actor 上串行，所以不会发生竞争。
 */
public interface MatchQueueStore {

    /**
     * 入队 / 覆盖一个玩家的匹配意图。
     *
     * @param intent 匹配意图（userId 为 member 身份，enqueuedAtMs 为 score）
     */
    void enqueue(MatchIntent intent);

    /** 取消一个玩家的匹配（幂等：不在队列里也不报错）。 */
    void cancel(String roomType, int ratingBucket, long userId);

    /**
     * 按入队时间升序取候选；不修改队列。
     *
     * @param limit 最多取几条（防止一次拉太多）
     */
    List<StoredMatchIntent> snapshot(String roomType, int ratingBucket, int limit);

    /** 从队列移除若干玩家（凑桌成功后调用），返回实际移除数。 */
    int removeAll(String roomType, int ratingBucket, List<Long> userIds);
}
