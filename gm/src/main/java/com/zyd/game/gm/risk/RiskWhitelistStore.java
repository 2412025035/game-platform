package com.zyd.game.gm.risk;

import java.util.List;

/**
 * 白名单的存储（{@code platform_gm.risk_whitelist}）。
 *
 * <p>只做插入与「按 id 撤销一个时间戳」，不物理删除：撤销后行仍在，供事后追问。
 */
public interface RiskWhitelistStore {

    /** 插入一条，返回带 id 的行。 */
    RiskWhitelistEntry insert(EntityType targetType, String targetValue, String environment,
                              String reason, String operator, long expireAtMs, long createdAtMs);

    /**
     * 撤销一条（条件更新：只有未撤销时生效）。
     *
     * @return {@code true} = 本次撤销成功；{@code false} = 已撤销
     */
    boolean revoke(long whitelistId, long revokedAtMs);

    /** 按 id 查。 */
    java.util.Optional<RiskWhitelistEntry> find(long whitelistId);

    /**
     * 查某个目标当前有效（未撤销、未过期）的白名单。
     *
     * @param environment 环境；只有该环境的行有效
     */
    List<RiskWhitelistEntry> findActive(EntityType targetType, String targetValue, String environment,
                                        long nowMs);

    /** 列全部（含过期与已撤销，页面用），最新的在前。 */
    List<RiskWhitelistEntry> list(int limit);
}
