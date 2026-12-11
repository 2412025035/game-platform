package com.zyd.game.rpc.account;

import com.zyd.game.rpc.peer.contract.PeerContract;

/**
 * <b>用户解析契约</b>：{@code user.resolveOrCreate}。
 *
 * <p>服务端实现在用户的所有者（该 zone 的游戏服）；调用方是登录网关。
 * 网关不直连分片库：建号、建用户、分配 userId 都是所有者的职责。
 *
 * <p><b>幂等</b>：同一 {@code (accountId, zoneId)} 重复调用必须返回同一个 {@code userId}。
 * 合服后的有效 zoneId 由服务端按目录解析，调用方传请求值即可。
 *
 * <p><b>并发</b>：同一账号在多个网关实例上同时选服是可能的，唯一性必须由存储保证。
 */
@PeerContract("user")
public interface UserResolveContract {

    /**
     * 解析或创建用户。
     *
     * @param request 账号与目标区服
     * @return 用户 id 与是否新建
     */
    UserResolveReply resolveOrCreate(UserResolveRequest request);
}
