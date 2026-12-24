package com.zyd.game.rpc.settlement;

import com.zyd.game.rpc.peer.contract.PeerContract;

/**
 * <b>结算入账契约</b>：{@code user.settlement.apply}（跨服结算回源到玩家所属游戏服）。
 *
 * <h2>为什么不是复用 {@code user.mail.deliver}</h2>
 * 邮件是「先送到、玩家后领」，它把一次结算拆成两次动作；积分 / 战绩要的是<b>立刻入账</b>，
 * 并且要一个「入账后的累计值」作为应答。两者的幂等键与失败语义都不同
 * （邮件按 {@code sourceCommandId} 判重、允许长期延迟；结算按 {@code (roundId, userId)} 判重、
 * 重投必须返回同一结论）。共用一条通道会让调用方在「这封邮件到底算不算结算」上自行发挥。
 *
 * <h2>幂等</h2>
 * 同一 {@code (roundId, userId)} 重复调用返回 {@code DUPLICATE}（正常结果），玩家数据只改一次。
 */
@PeerContract("user.settlement")
public interface SettlementContract {

    /**
     * 入账一份结算。
     *
     * @return 结论；重复投递返回 {@code DUPLICATE}
     */
    SettlementApplyReply apply(SettlementApplyRequest request);
}
