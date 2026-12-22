package com.zyd.game.gm.risk;

/**
 * <b>一条待审核的线索</b>（{@code platform_gm.risk_review} 的一行）。
 *
 * <p>它回答的是「为什么这个实体值得人看一眼」，不是最终结论；结论写在
 * {@code risk_action} 里。{@code signals} 只放计数与规则命中，不放玩家内容。
 *
 * @param reviewId   自增 id
 * @param entityType 实体类型
 * @param entityId   实体 id
 * @param level      送审时的档位（{@code L0..L6}）
 * @param reason     为什么进队列（规则名 / 来源，短）
 * @param signals    证据摘要（可空）
 * @param status     状态
 * @param source     来源：{@code decision-plane} / {@code offline-job} / {@code manual}
 * @param createdAtMs 入队时刻
 * @param decidedAtMs 处理时刻；未处理为 {@code null}
 * @param decidedBy  处理人；未处理为 {@code null}
 * @param decision   处理意见；未处理为 {@code null}
 * @param group      灰度/规则分组（旧行默认 {@code default}）
 */
public record RiskReview(long reviewId, EntityType entityType, String entityId, String level,
                         String reason, String signals, Status status, String source,
                         long createdAtMs, Long decidedAtMs, String decidedBy, String decision,
                         RiskGroup group) {

    /** 兼容旧调用点：未指定分组归默认组。 */
    public RiskReview(long reviewId, EntityType entityType, String entityId, String level,
                      String reason, String signals, Status status, String source,
                      long createdAtMs, Long decidedAtMs, String decidedBy, String decision) {
        this(reviewId, entityType, entityId, level, reason, signals, status, source,
                createdAtMs, decidedAtMs, decidedBy, decision, RiskGroup.DEFAULT);
    }

    /** 审核状态。 */
    public enum Status {

        /** 待人处理。 */
        PENDING,

        /** 确认有风险，已按处置处理（通常伴随 BAN / RESTRICT）。 */
        APPROVED,

        /** 确认作弊并封禁。 */
        BANNED,

        /** 误报，关闭线索（不做任何处置）。 */
        DISMISSED;

        public boolean pending() {
            return this == PENDING;
        }
    }

    /**
     * 一条新线索（还没有 id 与处理结果）。
     *
     * @param entityType 实体类型
     * @param entityId   实体 id
     * @param level      档位
     * @param reason     原因
     * @param signals    证据摘要（可空）
     * @param source     来源
     * @param createdAtMs 入队时刻
     * @param group      灰度/规则分组；{@code null} = 默认组
     */
    public record NewReview(EntityType entityType, String entityId, String level, String reason,
                            String signals, String source, long createdAtMs, RiskGroup group) {

        /** 兼容旧调用点：未指定分组归默认组。 */
        public NewReview(EntityType entityType, String entityId, String level, String reason,
                         String signals, String source, long createdAtMs) {
            this(entityType, entityId, level, reason, signals, source, createdAtMs, RiskGroup.DEFAULT);
        }

        public NewReview {
            group = group == null ? RiskGroup.DEFAULT : group;
            if (entityType == null) {
                throw new IllegalArgumentException("entityType 不能为空");
            }
            entityId = entityType.normalizeId(entityId);
            if (level == null || level.isBlank()) {
                throw new IllegalArgumentException("level 不能为空");
            }
            if (reason == null || reason.isBlank() || reason.length() > 64) {
                throw new IllegalArgumentException("reason 必填且不超过 64 字符");
            }
            if (signals != null && signals.length() > 2048) {
                throw new IllegalArgumentException("signals 过长（最多 2048）");
            }
            if (source == null || source.isBlank() || source.length() > 32) {
                throw new IllegalArgumentException("source 必填且不超过 32 字符");
            }
        }
    }
}
