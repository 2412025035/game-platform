package com.zyd.game.gm.risk;

/**
 * <b>一次处置</b>（{@code platform_gm.risk_action} 的一行）：谁、对谁、做了什么、为什么、何时到期。
 *
 * <p>只增不改：解封是另起一行 {@link RiskActionType#UNBAN}，不是改封禁行。
 * 这样「封过几次、谁解的、隔了多久」都能从流水里读出来。
 *
 * @param actionId   自增 id
 * @param entityType 实体类型
 * @param entityId   实体 id
 * @param action     处置动作
 * @param reason     原因（人读）
 * @param evidence   依据摘要（可空）
 * @param operator   操作员；自动处置为 {@code system}
 * @param expireAtMs 到期时刻；{@code null} = 不自动到期
 * @param createdAtMs 发生时刻
 * @param group      灰度/规则分组（看板按组统计用；旧行默认 {@code default}）
 */
public record RiskActionRecord(long actionId, EntityType entityType, String entityId,
                               RiskActionType action, String reason, String evidence,
                               String operator, Long expireAtMs, long createdAtMs, RiskGroup group) {

    /** 兼容旧调用点：未指定分组归默认组。 */
    public RiskActionRecord(long actionId, EntityType entityType, String entityId,
                            RiskActionType action, String reason, String evidence,
                            String operator, Long expireAtMs, long createdAtMs) {
        this(actionId, entityType, entityId, action, reason, evidence, operator, expireAtMs, createdAtMs,
                RiskGroup.DEFAULT);
    }

    /**
     * 一条待写入的处置。
     *
     * @param entityType 实体类型
     * @param entityId   实体 id
     * @param action     动作
     * @param reason     原因（必填：没有原因的处置无法追责）
     * @param evidence   依据（可空）
     * @param operator   操作员
     * @param expireAtMs 到期时刻（可空）
     * @param createdAtMs 发生时刻
     * @param group      灰度/规则分组；{@code null} = 默认组
     */
    public record NewAction(EntityType entityType, String entityId, RiskActionType action,
                            String reason, String evidence, String operator, Long expireAtMs,
                            long createdAtMs, RiskGroup group) {

        /** 兼容旧调用点：未指定分组归默认组。 */
        public NewAction(EntityType entityType, String entityId, RiskActionType action,
                         String reason, String evidence, String operator, Long expireAtMs,
                         long createdAtMs) {
            this(entityType, entityId, action, reason, evidence, operator, expireAtMs, createdAtMs,
                    RiskGroup.DEFAULT);
        }

        public NewAction {
            group = group == null ? RiskGroup.DEFAULT : group;
            if (entityType == null || action == null) {
                throw new IllegalArgumentException("entityType 与 action 不能为空");
            }
            entityId = entityType.normalizeId(entityId);
            if (reason == null || reason.isBlank() || reason.length() > 512) {
                throw new IllegalArgumentException("原因必填且不超过 512 字符");
            }
            if (evidence != null && evidence.length() > 2048) {
                throw new IllegalArgumentException("证据摘要过长（最多 2048）");
            }
            if (operator == null || operator.isBlank()) {
                throw new IllegalArgumentException("operator 不能为空");
            }
            if (expireAtMs != null && expireAtMs <= createdAtMs) {
                throw new IllegalArgumentException("到期时刻必须晚于现在：" + expireAtMs);
            }
        }
    }
}
