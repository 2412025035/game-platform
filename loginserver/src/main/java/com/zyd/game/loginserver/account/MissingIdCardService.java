package com.zyd.game.loginserver.account;

import com.zyd.game.rpc.account.AuthIdCardReply;
import com.zyd.game.rpc.account.AuthIdCardRequest;

/**
 * 没有配置契约对端时的实现：<b>调用即失败并说明缺什么</b>。
 *
 * <p>刻意不返回「核验通过」或任何假结果：那会让客户端以为实名成功，
 * 而账号表里什么都没有，错误点离真正的原因很远。
 */
final class MissingIdCardService implements IdCardService {

    @Override
    public AuthIdCardReply auth(AuthIdCardRequest request) {
        throw new IllegalStateException(
                "没有配置账号契约对端（login.account.peer）：account.authIdCard 不可用"
                        + "（见 archive/plans/done/login-gateway-plan.md §6）。");
    }
}
