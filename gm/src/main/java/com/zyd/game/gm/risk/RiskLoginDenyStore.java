package com.zyd.game.gm.risk;

import java.util.List;
import java.util.Optional;

/**
 * 登录拒绝表的存储（{@code platform_gm.risk_login_deny}）。
 *
 * <p>本表是权威；Redis 镜像由 {@link RiskDenyMirror} 负责。
 */
public interface RiskLoginDenyStore {

    /** 插入一条拒绝，返回带 id 的行（同一实体允许多行：较晚的 untilMs 更大即覆盖）。 */
    RiskLoginDeny insert(EntityType entityType, String entityId, String reason, String operator,
                         long untilMs, long createdAtMs);

    /** 插入一条拒绝并指定灰度/规则分组；默认实现忽略分组（兼容旧实现）。 */
    default RiskLoginDeny insert(RiskGroup group, EntityType entityType, String entityId, String reason,
                                 String operator, long untilMs, long createdAtMs) {
        return insert(entityType, entityId, reason, operator, untilMs, createdAtMs);
    }

    /** 按 id 查。 */
    Optional<RiskLoginDeny> find(long denyId);

    /** 查某实体当前生效（未撤销、未到期）的拒绝，最晚到期的在前。 */
    List<RiskLoginDeny> findActive(EntityType entityType, String entityId, long nowMs);

    /**
     * 撤销该实体全部生效中的拒绝（条件更新）。
     *
     * @return 撤销的行数
     */
    int revokeActive(EntityType entityType, String entityId, long revokedAtMs);

    /** 列全部（含过期与已撤销），最新的在前。 */
    List<RiskLoginDeny> list(int limit);
}
