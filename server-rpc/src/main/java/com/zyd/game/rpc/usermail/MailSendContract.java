package com.zyd.game.rpc.usermail;

import com.zyd.game.rpc.peer.contract.PeerContract;

/** GM 直发指定玩家邮件；与跨服奖励 deliver 分开，保留真实 operator/reason。 */
@PeerContract("user.mail")
public interface MailSendContract {

    MailSendReply send(MailSendRequest request);
}
