package com.zyd.game.rpc.match;

/**
 * 入队结果：是否已入队以及当前排队位置（从 1 开始；未入队时为 0）。
 *
 * @param accepted 是否成功入队
 * @param position 当前排队位置（从 1 开始；未入队时为 0）
 * @param reason   机器可读结果码（成功时为 OK）
 */
public record MatchJoinReply(boolean accepted, int position, String reason) {
}
