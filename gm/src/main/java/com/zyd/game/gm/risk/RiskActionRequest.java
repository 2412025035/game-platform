package com.zyd.game.gm.risk;

/**
 * <b>一次处置请求</b>：执行端需要的全部信息（不含存储与时钟）。
 *
 * <p>它描述的是「决定要做什么」，不是「已经做了什么」：结果由
 * {@link RiskActionHandler#apply} 返回的 {@link ActionResult} 表达，再补一行流水。
 *
 * @param entityType  实体类型
 * @param entityId    实体 id
 * @param action      要执行的动作（一定是执行端声明支持的那种）
 * @param level       触发它的档位
 * @param reason      原因（规则命中，短）
 * @param evidence    证据摘要（计数）
 * @param requestedAtMs 决策时刻（执行端据此设到期时间）
 */
public record RiskActionRequest(EntityType entityType, String entityId, RiskActionType action,
                                RiskLevel level, String reason, String evidence,
                                long requestedAtMs) {

    public RiskActionRequest {
        if (entityType == null || action == null || level == null) {
            throw new IllegalArgumentException("entityType / action / level 不能为空");
        }
        entityId = entityType.normalizeId(entityId);
        reason = reason == null ? "" : reason;
        evidence = evidence == null ? "" : evidence;
    }
}
