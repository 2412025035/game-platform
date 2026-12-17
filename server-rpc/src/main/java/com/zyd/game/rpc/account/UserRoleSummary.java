package com.zyd.game.rpc.account;

import java.nio.charset.StandardCharsets;

/**
 * 账号在某个原始区服下的角色映射摘要。
 *
 * @param zoneId           {@code account2zone.ZoneId}，合服后仍是角色来源区号
 * @param userId           角色 id
 * @param lastLoginTimeMs  最近登录时间；无记录或主体行缺失时为 0
 * @param dataAvailable    是否读到账号/区号一致的 userdata；false 表示 mapping 的主体行待修复
 * @param roleName         {@code majesty.Nickname}；角色资料缺失时为 null
 */
public record UserRoleSummary(int zoneId, long userId, long lastLoginTimeMs, boolean dataAvailable,
                              String roleName) {

    public UserRoleSummary {
        if (zoneId <= 0 || userId <= 0) {
            throw new IllegalArgumentException("角色摘要的 zoneId/userId 必须为正：" + zoneId + "/" + userId);
        }
        if (lastLoginTimeMs < 0) {
            throw new IllegalArgumentException("lastLoginTimeMs 不能为负：" + lastLoginTimeMs);
        }
        if (roleName != null && roleName.getBytes(StandardCharsets.UTF_8).length
                > UserRolesRequest.MAX_ROLE_NAME_BYTES) {
            throw new IllegalArgumentException("roleName 超过 UTF-8 字节上限：" + userId);
        }
    }

    /** 兼容只关心账号映射/登录时间的既有调用与测试；角色名未知。 */
    public UserRoleSummary(int zoneId, long userId, long lastLoginTimeMs, boolean dataAvailable) {
        this(zoneId, userId, lastLoginTimeMs, dataAvailable, null);
    }
}
