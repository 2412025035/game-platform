package com.zyd.game.loginserver.account;

/**
 * 没有配置账号契约对端时的实现：<b>调用即失败并说明缺什么</b>。
 *
 * <p>刻意不返回 0 或任何假 id：那会让登录链路「看起来成功」，
 * 而下游会在一个不存在的账号上继续执行，错误点离真正的原因很远。
 */
final class MissingAccountService implements AccountService {

    @Override
    public long resolveOrCreateAccount(String platform, int channelId, String thirdAccount) {
        throw new IllegalStateException(
                "没有配置账号契约对端（login.account.peer）。网关不直接写分片库："
                        + "请配置游戏服的互调地址，并先在它那里部署 account.resolveOrCreate"
                        + "（见 docs/login-gateway-plan.md §6）。");
    }

    @Override
    public long resolveOrCreateUser(long accountId, int zoneId) {
        throw new IllegalStateException(
                "没有配置账号契约对端（login.account.peer）：user.resolveOrCreate 不可用"
                        + "（见 docs/login-gateway-plan.md §6）。");
    }
}
