package com.zyd.game.rpc.match;

/**
 * 凭一次性房间票据进入跨服房间（{@code room.enterByTicket}）。
 *
 * <p><b>与 {@link RoomEnterRequest} 的区别</b>：路径 A 由游戏服代理进房，带 {@code userId/roomId/leaseEpoch}，
 * 不消费票据；本请求只带票据 nonce 与玩家所在区服，票据里的
 * {@code userId/roomId/leaseEpoch} 由跨服消费票据后读出并校验。
 *
 * @param requestId 调用方生成的幂等 id
 * @param nonce     票据里的 nonce（决定 Redis 键 {@code roomticket:<nonce>}）
 * @param zoneId    玩家所属游戏服区服（推送回源的落点）
 */
public record RoomTicketEnterRequest(String requestId, String nonce, int zoneId) {
}
