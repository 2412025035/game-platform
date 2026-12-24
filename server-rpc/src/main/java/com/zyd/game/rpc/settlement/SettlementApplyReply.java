package com.zyd.game.rpc.settlement;

/**
 * 结算入账的结论。
 *
 * <h2>为什么是三态而不是布尔</h2>
 * 调用方（跨服）对「第一次入账」与「重复投递命中」要做的事不同：前者要对账、留记录，
 * 后者是<b>正常结果</b>、不该重试也不该告警。压成 true/false 就无法区分。
 *
 * @param applied 本次是否真的改了玩家数据（{@code false} + {@code DUPLICATE} = 之前已入账）
 * @param reason  机器可读原因：{@code OK} / {@code DUPLICATE} / {@code REJECTED} / {@code BAD_REQUEST}
 * @param scoreAfter 入账后的累计分；未入账时为 0（不读库，避免一次重试变成一次查询）
 */
public record SettlementApplyReply(boolean applied, String reason, long scoreAfter) {

    public SettlementApplyReply {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason 不能为空");
        }
    }

    public static SettlementApplyReply applied(long scoreAfter) {
        return new SettlementApplyReply(true, "OK", scoreAfter);
    }

    public static SettlementApplyReply duplicate() {
        return new SettlementApplyReply(false, "DUPLICATE", 0L);
    }

    public static SettlementApplyReply rejected(String reason) {
        return new SettlementApplyReply(false, reason, 0L);
    }
}
