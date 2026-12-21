package com.zyd.game.gm.risk;

/**
 * <b>一条登录 / 连接拒绝</b>（{@code platform_gm.risk_login_deny} 的一行）。
 *
 * <p>本表是权威与审计；loginserver 读的是 Redis 里的镜像（{@code rs:deny:<type>:<id>}），
 * 由 {@link RiskDenyMirror} 同步。不提供永久拒绝：{@code untilMs} 必填。
 *
 * @param denyId      自增 id
 * @param entityType  实体类型
 * @param entityId    实体 id
 * @param reason      原因
 * @param operator    操作员
 * @param untilMs     拒绝到什么时候
 * @param createdAtMs 创建时刻
 * @param revokedAtMs 解除时刻；{@code null} = 未解除
 */
public record RiskLoginDeny(long denyId, EntityType entityType, String entityId, String reason,
                            String operator, long untilMs, long createdAtMs, Long revokedAtMs) {

    /** 在给定时刻是否仍然生效。 */
    public boolean activeAt(long nowMs) {
        return revokedAtMs == null && untilMs > nowMs;
    }
}
