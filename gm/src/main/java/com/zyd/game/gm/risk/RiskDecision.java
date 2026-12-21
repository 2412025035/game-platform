package com.zyd.game.gm.risk;

import java.util.List;

/**
 * <b>决策面的一条结论</b>：对某个实体算出的档位、命中规则与建议动作。
 *
 * <p>它是「建议」，不是处置：只有 {@link #level()} 达到 L5 时才会被写入审核队列，
 * L6 永远不自动产生。{@code evidenceSummary} 只含计数，不含玩家内容。
 *
 * @param entityType     实体类型
 * @param entityId       实体 id
 * @param level          档位（L0..L5）
 * @param ruleHits       命中的规则名（日志与证据用，不下发客户端）
 * @param suggestedAction 建议动作；L0 为 {@code null}
 * @param evidenceSummary 证据摘要（计数）
 */
public record RiskDecision(EntityType entityType, String entityId, RiskLevel level,
                           List<String> ruleHits, RiskActionType suggestedAction,
                           String evidenceSummary) {

    public RiskDecision {
        if (entityType == null || entityId == null || level == null) {
            throw new IllegalArgumentException("entityType / entityId / level 不能为空");
        }
        ruleHits = ruleHits == null ? List.of() : List.copyOf(ruleHits);
    }

    /** 是否值得进审核队列（L5 及以上；规则不会产生 L6）。 */
    public boolean needsReview() {
        return level == RiskLevel.L5;
    }

    /** 档位的短名（写进审核队列的 {@code Level} 列，如 {@code L5}）。 */
    public String levelCode() {
        return level.name().substring(0, 2);
    }
}
