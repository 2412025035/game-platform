package com.zyd.game.crossserver.ticket;

/**
 * <b>一次性房间票据的拒绝原因</b>（机器可读；调用方据此区分「重放」与「过期/伪造」）。
 *
 * <ul>
 *   <li>{@link #REPLAYED}：票据已被消费过（GETDEL 没取到值）—— <b>正常防重放结果</b>，不要重试；</li>
 *   <li>{@link #EXPIRED}：超过了票据自己的 {@code expireAtMs}；</li>
 *   <li>{@link #BAD_TICKET}：载荷损坏、字段非法或签名缺失；</li>
 *   <li>{@link #UNAVAILABLE}：Redis 不可达 —— <b>不是业务拒绝</b>，调用方应重试或退回路径 A。</li>
 * </ul>
 */
public enum TicketRejectReason {
    REPLAYED,
    EXPIRED,
    BAD_TICKET,
    UNAVAILABLE
}
