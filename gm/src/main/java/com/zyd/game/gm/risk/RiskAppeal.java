package com.zyd.game.gm.risk;

/**
 * <b>一条申诉</b>（{@code platform_gm.risk_appeal} 的一行）。
 *
 * <p>它回答的是「玩家说我们搞错了，这是不是真的」；处理结果写在 {@code handleResult}，
 * 并且接受申诉时服务层会真正解除该实体的登录拒绝。{@code content} 是玩家原文，
 * 页面只显示摘要，原文不进处置流水。
 *
 * @param appealId    自增 id
 * @param entityType  申诉对象类型
 * @param entityId    申诉对象 id
 * @param userId      提交申诉的玩家；客服代录时可为 {@code null}
 * @param content     玩家申诉原文
 * @param status      状态
 * @param handleResult 处理结论；未处理为 {@code null}
 * @param operator    处理人；未处理为 {@code null}
 * @param createdAtMs 提交时刻
 * @param decidedAtMs 处理时刻；未处理为 {@code null}
 */
public record RiskAppeal(long appealId, EntityType entityType, String entityId, Long userId,
                         String content, Status status, String handleResult, String operator,
                         long createdAtMs, Long decidedAtMs) {

    /** 申诉状态。 */
    public enum Status {

        /** 待处理。 */
        PENDING,

        /** 申诉成立：解除该实体生效中的登录拒绝。 */
        ACCEPTED,

        /** 申诉不成立：保持原处置，只留证据。 */
        REJECTED;

        public boolean pending() {
            return this == PENDING;
        }
    }

    /**
     * 一条新申诉（还没有 id 与处理结果）。
     *
     * @param entityType 申诉对象类型
     * @param entityId   申诉对象 id
     * @param userId     提交申诉的玩家（可空）
     * @param content    玩家申诉原文
     * @param createdAtMs 提交时刻
     */
    public record NewAppeal(EntityType entityType, String entityId, Long userId, String content,
                            long createdAtMs) {

        public NewAppeal {
            if (entityType == null) {
                throw new IllegalArgumentException("entityType 不能为空");
            }
            entityId = entityType.normalizeId(entityId);
            if (userId != null && userId <= 0) {
                throw new IllegalArgumentException("userId 必须为正：" + userId);
            }
            if (content == null || content.isBlank()) {
                throw new IllegalArgumentException("申诉内容必填");
            }
            content = content.trim();
            if (content.length() > 2048) {
                throw new IllegalArgumentException("申诉内容过长（最多 2048）");
            }
        }
    }
}
