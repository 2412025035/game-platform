package com.zyd.game.rpc.account;

import com.zyd.game.rpc.peer.contract.PeerContract;

/**
 * <b>实名校验契约</b>：{@code account.authIdCard}。
 *
 * <p>服务端实现在账号的所有者（游戏服）；调用方是登录网关的实名接口。
 *
 * <p><b>幂等</b>：已实名的账号再调用返回 {@link AuthIdCardOutcome#ALREADY_AUTHENTICATED}，
 * 不覆盖已有实名信息。
 *
 * <p><b>失败语义</b>：业务失败通过 {@link AuthIdCardOutcome} 返回；库不可用等
 * 基础设施错误要<b>抛异常</b>（框架折成 {@code FAILED}），不要折成
 * {@link AuthIdCardOutcome#SERVER_ERROR} 假装「核验过了但服务出错」。
 */
@PeerContract("account")
public interface AuthIdCardContract {

    /**
     * 核验并写入实名。
     *
     * @param request 账号与实名信息
     * @return 结果与是否成年
     */
    AuthIdCardReply authIdCard(AuthIdCardRequest request);
}
