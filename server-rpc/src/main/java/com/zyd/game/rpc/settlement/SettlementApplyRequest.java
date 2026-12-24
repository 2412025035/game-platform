package com.zyd.game.rpc.settlement;

/**
 * 跨服 → 游戏服的<b>结算入账请求</b>（一局结算里某个玩家那一份）。
 *
 * <h2>幂等键是 {@code (roundId, userId)}</h2>
 * 一局的身份由跨服给出（{@code roomId#round}），一个玩家在一局里只有一条结算。
 * 重投、切主后的重复投递、RPC 超时重试都用同一对键；接收方据此判重，
 * 所以「同一 roundId 重投 N 次只落账一次」是接收方的责任，不依赖投递方不重试。
 *
 * <h2>为什么带 roomId / roomTypeId / seat</h2>
 * 它们不参与判重，只用于复盘：一条结算记录要能回答「这分是从哪张桌、哪个座位来的」。
 * 判重只用 {@code roundId + userId}，多带字段永远不会改变「是否已入账」的结论。
 *
 * @param roundId    一局身份（{@code roomId#round}）
 * @param roomId     房号
 * @param roomTypeId 房型
 * @param userId     入账的玩家
 * @param seat       座位号（复盘用）
 * @param scoreDelta 本局分数变化（可为负）
 * @param winnerSeat 胜者座位；{@code -1} = 平局或无单一胜者
 * @param summary    人读摘要
 * @param detail     可选的战绩详情字节（玩法自己的编码）
 */
public record SettlementApplyRequest(String roundId, String roomId, String roomTypeId, long userId, int seat,
                                     long scoreDelta, int winnerSeat, String summary, byte[] detail) {

    public SettlementApplyRequest {
        if (roundId == null || roundId.isBlank()) {
            throw new IllegalArgumentException("roundId 不能为空：它是幂等键的一半");
        }
        if (roomId == null || roomId.isBlank()) {
            throw new IllegalArgumentException("roomId 不能为空");
        }
        if (roomTypeId == null || roomTypeId.isBlank()) {
            throw new IllegalArgumentException("roomTypeId 不能为空");
        }
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        summary = summary == null ? "" : summary;
        detail = detail == null ? new byte[0] : detail.clone();
    }

    @Override
    public byte[] detail() {
        return detail.clone();
    }
}
