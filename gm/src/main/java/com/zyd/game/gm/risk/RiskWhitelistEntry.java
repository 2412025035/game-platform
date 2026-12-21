package com.zyd.game.gm.risk;

/**
 * <b>一条白名单</b>（{@code platform_gm.risk_whitelist} 的一行）。
 *
 * <p>两个硬约束：<b>必须带环境</b>（只有配置的那个环境生效，生产默认不生效），
 * <b>必须有到期时间</b>（临时放宽不能变成永久后门）。
 *
 * @param whitelistId 自增 id
 * @param targetType  目标类型
 * @param targetValue 目标值
 * @param environment 生效环境
 * @param reason      原因
 * @param operator    操作员
 * @param expireAtMs  到期时刻
 * @param createdAtMs 创建时刻
 * @param revokedAtMs 撤销时刻；{@code null} = 未撤销
 */
public record RiskWhitelistEntry(long whitelistId, EntityType targetType, String targetValue,
                                 String environment, String reason, String operator,
                                 long expireAtMs, long createdAtMs, Long revokedAtMs) {

    /** 在给定时刻是否仍在生效（未撤销且未过期）。 */
    public boolean activeAt(long nowMs) {
        return revokedAtMs == null && expireAtMs > nowMs;
    }
}
