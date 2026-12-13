package com.zyd.game.loginserver.api;

import com.zyd.game.rpc.account.AuthIdCardOutcome;

/** 实名请求；账号只从一次性 idCardTicket 获得。 */
public record AuthIdCardApiRequest(String idCardTicket, String name, String idCard) {

    public record Result(AuthIdCardOutcome outcome, boolean adult) {
    }
}
