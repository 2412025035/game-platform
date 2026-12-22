package com.zyd.game.rpc.match;

/**
 * 取消匹配结果（幂等：玩家不在队列里也视为已取消）。
 *
 * @param cancelled 是否确实取消了队列中的意图
 * @param reason    机器可读结果码（成功时为 OK）
 */
public record MatchCancelReply(boolean cancelled, String reason) {
}
