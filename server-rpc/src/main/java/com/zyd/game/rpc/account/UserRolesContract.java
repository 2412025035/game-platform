package com.zyd.game.rpc.account;

import com.zyd.game.rpc.peer.contract.PeerContract;

/** 按账号查询已有角色摘要；只读，不创建账号或角色。 */
@PeerContract("user")
public interface UserRolesContract {

    UserRolesReply listRoles(UserRolesRequest request);
}
