package com.zyd.game.rpc.account;

/** @param accountId 只能由已验证的登录票据在网关侧解析，不接受客户端直接指定。 */
public record UserRolesRequest(long accountId) {

    public UserRolesRequest {
        if (accountId <= 0) {
            throw new IllegalArgumentException("accountId 必须为正：" + accountId);
        }
    }
}
