package com.zyd.game.gm.risk;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * <b>把决策结论换算成「要做的效果」</b>（纯计算，不碰 IO）。
 *
 * <p>效果只有两种，都是对实体的、可重复执行的：
 * <ul>
 *   <li>{@link Effect.Kind#ENQUEUE_REVIEW}：写一条审核线索（L5，带规则命中证据）；</li>
 *   <li>{@link Effect.Kind#OBSERVE}：写一条观察处置（L1..L4，只留证据，不限制玩家）。</li>
 * </ul>
 *
 * <h2>幂等靠什么</h2>
 * 决策面每 10~30 秒跑一轮，同一个实体在窗口里会反复命中。
 * 效果带去重键（{@code kind:type:id:level:rules}），由调用方用「最近已执行过的键」
 * 过滤，这样同一结论在一个冷却期内只落一次；证据变化（规则命中不同）会得到新键，
 * 需要重新记录。
 *
 * <p><b>并发</b>：不可变，纯函数。
 */
public final class RiskDecisionPlanner {

    /**
     * 一条效果。
     *
     * @param kind        效果类型
     * @param decision    来源结论
     * @param reason      写进队列 / 流水的原因（规则命中，短）
     * @param evidence    证据摘要（计数）
     * @param dedupeKey   去重键
     */
    public record Effect(Kind kind, RiskDecision decision, String reason, String evidence,
                         String dedupeKey) {

        /** 效果类型。 */
        public enum Kind {
            /** 写审核线索（L5）。 */
            ENQUEUE_REVIEW,
            /** 写观察处置（L1..L4）。 */
            OBSERVE
        }
    }

    private RiskDecisionPlanner() {
    }

    /**
     * 规划一批结论的效果。
     *
     * @param decisions 结论（可含 L0：会被跳过）
     * @return 效果（同一批里按键去重，保持首次出现的顺序）
     */
    public static List<Effect> plan(List<RiskDecision> decisions) {
        if (decisions == null || decisions.isEmpty()) {
            return List.of();
        }
        List<Effect> effects = new ArrayList<>(decisions.size());
        Set<String> seen = new LinkedHashSet<>();
        for (RiskDecision decision : decisions) {
            if (decision == null || decision.level() == RiskLevel.L0) {
                continue;
            }
            Effect effect = toEffect(decision);
            if (seen.add(effect.dedupeKey())) {
                effects.add(effect);
            }
        }
        return effects;
    }

    /** 单条结论的效果（L0 返回 {@code null}）。 */
    public static Effect toEffect(RiskDecision decision) {
        if (decision == null || decision.level() == RiskLevel.L0) {
            return null;
        }
        String reason = decision.ruleHits().isEmpty() ? "decision-plane" : String.join(",", decision.ruleHits());
        // 原因列上限 64，证据列上限 2048：截断在这里做，免得存储层抛异常害整轮停摆。
        if (reason.length() > 64) {
            reason = reason.substring(0, 64);
        }
        String key = (decision.needsReview() ? "r" : "o") + ":" + decision.entityType().code() + ":"
                + decision.entityId() + ":" + decision.level() + ":" + reason;
        return new Effect(decision.needsReview() ? Effect.Kind.ENQUEUE_REVIEW : Effect.Kind.OBSERVE,
                decision, reason, decision.evidenceSummary(), key);
    }
}
