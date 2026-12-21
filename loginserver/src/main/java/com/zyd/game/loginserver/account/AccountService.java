package com.zyd.game.loginserver.account;

import com.zyd.game.rpc.account.AccountResolveReply;
import com.zyd.game.rpc.account.UserResolveReply;
import com.zyd.game.rpc.account.UserResolveRequest;
import com.zyd.game.rpc.account.UserRolesReply;
import com.zyd.game.rpc.account.UserRolesRequest;

/** 账号与用户的内部契约端口；网关不直接读写账号/用户分片库。 */
public interface AccountService {

    AccountResolveReply resolveOrCreateAccount(String platform, int channelId, String thirdAccount);

    /**
     * 按指定 owner peer 解析角色。
     *
     * @param peer 目标游戏服 {@code host:port}；{@code null} 或空串 = 默认账号节点。
     *             多节点部署必须把路由结果传进来，不能把跨单元请求统一发给默认账号节点
     */
    UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer);

    /**
     * 角色查询（带区服 / 角色名筛选）。
     *
     * <p>{@code request} 已规范化：没有筛选条件时两个过滤字段都是「不过滤」。
     * 实现必须真正处理筛选条件，不能返回账号全量角色。
     */
    UserRolesReply listRoles(UserRolesRequest request);
}
