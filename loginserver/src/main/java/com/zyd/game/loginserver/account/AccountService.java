package com.zyd.game.loginserver.account;

import com.zyd.game.rpc.account.AccountResolveReply;
import com.zyd.game.rpc.account.UserResolveReply;
import com.zyd.game.rpc.account.UserResolveRequest;
import com.zyd.game.rpc.account.UserRolesReply;

/** 账号与用户的内部契约端口；网关不直接读写账号/用户分片库。 */
public interface AccountService {

    AccountResolveReply resolveOrCreateAccount(String platform, int channelId, String thirdAccount);

    UserResolveReply resolveOrCreateUser(UserResolveRequest request);

    /**
     * 按指定 owner peer 解析角色。默认实现忽略路由，供单节点/测试实现保持兼容；
     * 多节点客户端必须覆写它，不能把跨单元请求统一发给默认账号节点。
     */
    default UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
        return resolveOrCreateUser(request);
    }

    /** 角色 mapping 按 accountId 分片，默认账号 owner 即可读取全部区服，不需要广播。 */
    default UserRolesReply listRoles(long accountId) {
        throw new IllegalStateException("角色列表端口未实现");
    }
}
