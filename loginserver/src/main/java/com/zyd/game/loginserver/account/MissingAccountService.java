package com.zyd.game.loginserver.account;

import com.zyd.game.rpc.account.AccountResolveReply;
import com.zyd.game.rpc.account.UserResolveReply;
import com.zyd.game.rpc.account.UserResolveRequest;
import com.zyd.game.rpc.account.UserRolesReply;
import com.zyd.game.rpc.account.UserRolesRequest;

/** 未配置账号对端时显式失败，不返回假 id。 */
final class MissingAccountService implements AccountService {

    @Override
    public AccountResolveReply resolveOrCreateAccount(String platform, int channelId, String thirdAccount) {
        throw unavailable("account.resolveOrCreate");
    }

    @Override
    public UserResolveReply resolveOrCreateUser(UserResolveRequest request) {
        throw unavailable("user.resolveOrCreate");
    }

    @Override
    public UserRolesReply listRoles(long accountId) {
        throw unavailable("user.listRoles");
    }

    @Override
    public UserRolesReply listRoles(UserRolesRequest request) {
        throw unavailable("user.listRoles");
    }

    private static IllegalStateException unavailable(String operation) {
        return new IllegalStateException("没有配置账号契约对端（login.account.peer）：" + operation
                + " 不可用。请配置游戏服互调地址，网关不直接写账号/用户分片库。");
    }
}
