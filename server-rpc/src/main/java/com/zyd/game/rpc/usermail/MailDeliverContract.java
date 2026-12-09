package com.zyd.game.rpc.usermail;

import com.zyd.game.rpc.peer.contract.PeerContract;

/**
 * <b>邮件投递契约</b>：{@code user.mail.deliver}（跨服奖励的默认通道）。
 *
 * <p><b>为什么它不是一个「通用回源调用」</b>：邮件的关键语义是「幂等 + 不立即改库存」，
 * 与实时动作（扣费/砍价，走 {@code user.item.grant}）完全不同。共用一条泛化通道会让
 * 调用方在「这封邮件会不会重复发」上自行发挥，而判重必须由接收方与存储共同保证。
 */
@PeerContract("user.mail")
public interface MailDeliverContract {

    /**
     * 投递一封邮件。
     *
     * @return 投递结论；同一 {@code sourceCommandId} 重复投递返回 {@code DUPLICATE}（正常结果）
     */
    MailDeliverReply deliver(MailDeliverRequest request);
}
