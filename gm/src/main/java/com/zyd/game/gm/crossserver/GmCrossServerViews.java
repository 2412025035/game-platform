package com.zyd.game.gm.crossserver;

import java.util.List;

/**
 * 跨服匹配队列只读视图（纯数据）。
 *
 * <p>对外形状与队列键 / 成员编码解耦：页面按这些字段展示，编码变化只影响服务层。
 * 所有时间单位均为毫秒（{@code waitMs} 由服务端按同一时钟计算，不依赖浏览器时钟）。
 */
public final class GmCrossServerViews {

    private GmCrossServerViews() {
    }

    /**
     * 队列列表 + 扫描口径。
     *
     * @param nowMs      服务端当前时间（算的同一时刻）
     * @param maxQueues  本次扫描上限（达到且扫到了这么多键时 {@code truncated=true}，可能还有队列未列出）
     * @param truncated  结果是否可能被截断
     * @param queueCount 本次列出的队列数
     * @param totalWaiting 本次列出队列的等待人数合计
     * @param queues     队列摘要（按队列键字典序）
     */
    public record QueueBoard(long nowMs, int maxQueues, boolean truncated, int queueCount, long totalWaiting,
                             List<QueueSummary> queues) {
    }

    /**
     * 单个队列摘要。
     *
     * @param key               完整队列键（如 {@code match:g0:doudizhu:0}）
     * @param scope             组作用域（如 {@code g0}；不分组口径为 null）
     * @param roomType          房型（键无法解析时为 null）
     * @param ratingBucket      评分桶（键无法解析时为 null）
     * @param waiting           队列等待人数（ZCARD）
     * @param oldestEnqueuedAtMs 队首（最早入队）的入队时间；队列为空或成员脏数据时为 null
     * @param oldestWaitMs      队首已等待时长；无法计算时为 null
     */
    public record QueueSummary(String key, String scope, String roomType, Integer ratingBucket,
                               long waiting, Long oldestEnqueuedAtMs, Long oldestWaitMs) {
    }

    /**
     * 单个队列的成员明细。
     *
     * @param nowMs            服务端当前时间
     * @param key              队列键
     * @param scope            组作用域（可为 null）
     * @param roomType         房型（键无法解析时为 null）
     * @param ratingBucket     评分桶（键无法解析时为 null）
     * @param waiting          队列总人数（ZCARD）
     * @param returned         本次返回的成员条数
     * @param truncated        是否还有更多成员未返回（{@code waiting > returned} 或达到 limit）
     * @param skippedMalformed 成员编码无法解析而被跳过的条数（脏数据不阻断整页）
     * @param entries          成员明细（按入队顺序，position 从 1 开始）
     */
    public record QueueDetail(long nowMs, String key, String scope, String roomType, Integer ratingBucket,
                              long waiting, int returned, boolean truncated, int skippedMalformed,
                              List<QueueEntry> entries) {
    }

    /**
     * 队列里的一条匹配意图。
     *
     * @param position     队内位置（1 = 队首，最早入队）
     * @param userId       玩家 id
     * @param zoneId       区服 id
     * @param rating       评分
     * @param ratingBucket 评分桶（{@code rating / 300} 向下取整）
     * @param enqueuedAtMs 入队时间戳
     * @param waitMs       已等待时长
     * @param roomType     成员自描述的房型
     */
    public record QueueEntry(long position, long userId, int zoneId, int rating, int ratingBucket,
                             long enqueuedAtMs, long waitMs, String roomType) {
    }
}
