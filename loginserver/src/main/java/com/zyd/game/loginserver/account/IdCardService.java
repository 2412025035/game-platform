package com.zyd.game.loginserver.account;

import com.zyd.game.rpc.account.AuthIdCardReply;
import com.zyd.game.rpc.account.AuthIdCardRequest;

/**
 * 实名的<b>内部契约端口</b>：网关向账号所有者（游戏服）请求核验并写入。
 *
 * <p><b>网关不做核验</b>：第三方核验器、账号表写权限都在 {@code mainserver}；
 * 网关只转发已鉴权的请求（见 archive/plans/done/login-gateway-plan.md §6）。
 *
 * <p><b>幂等由对端保证</b>：已实名的账号再次请求返回 {@code ALREADY_AUTHENTICATED}。
 */
public interface IdCardService {

    /**
     * 核验并写入实名。
     *
     * @param request 账号与实名信息
     * @return 结果码与是否成年
     * @throws IllegalStateException 契约对端不可用（控制器折成 503）
     */
    AuthIdCardReply auth(AuthIdCardRequest request);
}
