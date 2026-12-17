package com.zyd.game.loginserver.account;

import com.zyd.game.rpc.account.AccountResolveReply;
import com.zyd.game.rpc.account.UserResolveReply;
import com.zyd.game.rpc.account.UserResolveRequest;
import com.zyd.game.rpc.account.UserRolesReply;
import com.zyd.game.rpc.account.UserRolesRequest;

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

    /**
     * 带筛选的角色查询。旧实现只能返回账号全量角色，因此带条件时绝不静默委托；
     * 无筛选请求仍可复用旧实现，避免测试桩和只读兼容代码无谓改动。
     */
    default UserRolesReply listRoles(UserRolesRequest request) {
        if (request.hasNameFilter() || request.hasZoneFilter()) {
            throw new IllegalStateException("当前 AccountService 实现不支持角色名/区服筛选");
        }
        return listRoles(request.accountId());
    }
}
