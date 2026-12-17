package com.zyd.game.rpc.account;

import java.nio.charset.StandardCharsets;

/**
 * 角色列表查询。
 *
 * @param accountId 只能由已验证的登录票据在网关侧解析，不接受客户端直接指定
 * @param roleName  可选角色名；非空时做区分大小写的包含匹配
 * @param zoneId    可选原始区服；0 表示全部区服，正数表示只查该区服
 */
public record UserRolesRequest(long accountId, String roleName, int zoneId) {

    /** 外部 majesty.Nickname 为 VARCHAR(18)，按 UTF-8 最多 72 字节；筛选词不超过该长度。 */
    public static final int MAX_ROLE_NAME_BYTES = 72;

    public UserRolesRequest {
        if (accountId <= 0) {
            throw new IllegalArgumentException("accountId 必须为正：" + accountId);
        }
        if (zoneId < 0) {
            throw new IllegalArgumentException("zoneId 不能为负：" + zoneId);
        }
        if (roleName != null && roleName.getBytes(StandardCharsets.UTF_8).length > MAX_ROLE_NAME_BYTES) {
            throw new IllegalArgumentException("roleName 超过 UTF-8 字节上限 " + MAX_ROLE_NAME_BYTES);
        }
    }

    public UserRolesRequest(long accountId) {
        this(accountId, null, 0);
    }

    /** 空白名称等价于不按名称过滤；只做 trim，不使用 SQL LIKE，避免 %/_ 被当成通配符。 */
    public UserRolesRequest normalized() {
        if (roleName == null) {
            return this;
        }
        String trimmed = roleName.trim();
        return trimmed.isEmpty() ? new UserRolesRequest(accountId, null, zoneId)
                : new UserRolesRequest(accountId, trimmed, zoneId);
    }

    public boolean hasNameFilter() {
        return roleName != null && !roleName.isEmpty();
    }

    public boolean hasZoneFilter() {
        return zoneId > 0;
    }
}
