package com.zyd.game.loginserver.api;

import com.zyd.game.rpc.account.AuthIdCardOutcome;

/**
 * 实名接口的请求体。
 *
 * <p><b>为什么用 {@code webSessionId} 而不是 {@code accountId}</b>：账号 id 是猜得到的，
 * 实名是一次性敏感操作，必须带「刚完成渠道鉴权」的短时凭证（见 {@code WebSessionStore}）。
 *
 * @param webSessionId 登录接口返回的短时凭证
 * @param name         真实姓名
 * @param idCard       身份证号
 */
public record AuthIdCardApiRequest(String webSessionId, String name, String idCard) {

    /**
     * 实名结果。
     *
     * @param outcome 结果码（与游戏服的结果语义一致）
     * @param adult   是否成年；只有成功 / 已实名时有意义
     */
    public record Result(AuthIdCardOutcome outcome, boolean adult) {
    }
}
