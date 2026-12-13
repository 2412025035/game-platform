package com.zyd.game.rpc.account;

import java.util.List;

/** @param roles 按原始 zoneId、userId 升序；空列表表示没有角色映射。 */
public record UserRolesReply(List<UserRoleSummary> roles) {

    public static final int MAX_ROLES = 256;

    public UserRolesReply {
        roles = roles == null ? List.of() : List.copyOf(roles);
        if (roles.size() > MAX_ROLES) {
            throw new IllegalArgumentException("角色数量超过上限：" + roles.size() + " > " + MAX_ROLES);
        }
    }
}
