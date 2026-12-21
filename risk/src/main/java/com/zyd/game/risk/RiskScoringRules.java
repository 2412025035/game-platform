package com.zyd.game.risk;

import java.util.ArrayList;
import java.util.List;

/**
 * <b>评分规则（本地规则版，纯计算）</b>：把 {@link RiskFacts} 换算成 {@link RiskScore}。
 *
 * <h2>为什么在本地也算一遍</h2>
 * 精确的评分归风控服务；但服务挂了、缓存抖了的时候，本地仍应能对「明显机械化」的号降档。
 * 本地只保留从事实即可判定的少数规则，宁可少判（漏判交给服务），不要误判。
 *
 * <h2>规则</h2>
 * <ul>
 *   <li><b>周期性</b>：同一指令间隔几乎相同的连击越长，越像脚本（权重最高）；</li>
 *   <li><b>被限频</b>：限频后仍在刷，说明它在被压着跑；</li>
 *   <li><b>门禁拒绝</b>：反复去碰被禁的功能；</li>
 *   <li><b>极小间隔</b>：人类物理上做不到的连发。</li>
 * </ul>
 *
 * <h2>阈值不写死在代码里</h2>
 * 全部来自 {@link RuleThresholds}，由组合根按运营参数构造；默认值只是保守起点。
 * <b>不下发理由给客户端</b>：告诉脚本作者哪条规则命中，等于教他绕过。
 *
 * <p><b>并发</b>：不可变，纯函数。
 */
public final class RiskScoringRules {

    /** 各规则的阈值。 */
    public record RuleThresholds(int repeatForL1, int repeatForL2, int repeatForL3,
                                 long throttledForL2, long gateRejectedForL3,
                                 long minIntervalMsForL2) {

        /** 保守默认：需要相当明显的机械行为才降档。 */
        public static final RuleThresholds DEFAULT =
                new RuleThresholds(5, 10, 20, 20, 10, 50);

        public RuleThresholds {
            if (repeatForL1 <= 0 || repeatForL2 < repeatForL1 || repeatForL3 < repeatForL2) {
                throw new IllegalArgumentException("周期性阈值必须为正且递增");
            }
            if (throttledForL2 <= 0 || gateRejectedForL3 <= 0 || minIntervalMsForL2 < 0) {
                throw new IllegalArgumentException("计数阈值必须为正");
            }
        }
    }

    private final RuleThresholds thresholds;

    /**
     * 机械度（{@link CommandSequenceFeatures}）达到它才加一次分；{@code 1.0} 以上 = 关闭。
     * 由组合根按运营参数构造，默认保守。
     */
    private final double likenessForL2;

    /** 各档的分数下界（从高到低比较）：与规则权重对齐，周期性命中 L3 规则即达 L3。 */
    private final int[] levelBounds = {60, 30, 10};

    public RiskScoringRules(RuleThresholds thresholds) {
        this(thresholds, 0.9);
    }

    /**
     * @param thresholds     阈值
     * @param likenessForL2  机械度达到它加一次分（{@code >= 1.0} 表示不启用）
     */
    public RiskScoringRules(RuleThresholds thresholds, double likenessForL2) {
        this.thresholds = thresholds == null ? RuleThresholds.DEFAULT : thresholds;
        if (!(likenessForL2 >= 0)) {
            throw new IllegalArgumentException("likenessForL2 不能为负：" + likenessForL2);
        }
        this.likenessForL2 = likenessForL2;
    }

    public static RiskScoringRules defaults() {
        return new RiskScoringRules(RuleThresholds.DEFAULT);
    }

    /**
     * 评分。
     *
     * @param facts 聚合事实（可空 = 无风险）
     * @return 分数、档位与命中的规则名
     */
    public RiskScore score(RiskFacts facts) {
        return score(facts, 0);
    }

    /**
     * 评分（带机械度）。
     *
     * @param facts          聚合事实（可空 = 无风险）
     * @param sequenceLikeness 0~1 的机械度（来自 {@link CommandSequenceFeatures}；负数 = 没有）
     * @return 分数、档位与命中的规则名
     */
    public RiskScore score(RiskFacts facts, double sequenceLikeness) {
        if (facts == null) {
            return RiskScore.none();
        }
        int score = 0;
        List<String> reasons = new ArrayList<>(4);

        int repeat = facts.maxRepeat();
        if (repeat >= thresholds.repeatForL3()) {
            score += 60;
            reasons.add("periodic>=L3");
        } else if (repeat >= thresholds.repeatForL2()) {
            score += 30;
            reasons.add("periodic>=L2");
        } else if (repeat >= thresholds.repeatForL1()) {
            score += 10;
            reasons.add("periodic>=L1");
        }

        if (facts.throttled() >= thresholds.throttledForL2()) {
            score += 25;
            reasons.add("throttled");
        }
        if (facts.gateRejected() >= thresholds.gateRejectedForL3()) {
            score += 30;
            reasons.add("gateRejected");
        }
        if (facts.minIntervalMs() >= 0 && facts.minIntervalMs() <= thresholds.minIntervalMsForL2()) {
            score += 20;
            reasons.add("minInterval");
        }
        if (sequenceLikeness >= 0 && sequenceLikeness >= likenessForL2) {
            // 机械度是综合特征：只在「明显机械」时加一次分，与周期性命中 L1 同权重。
            score += 10;
            reasons.add("sequenceLikeness");
        }

        return new RiskScore(score, levelOf(score), reasons);
    }

    /** 分数 → 档位：本地只到 L3（更高档必须由风控服务与人工确认）。 */
    RiskLevel levelOf(int score) {
        if (score >= levelBounds[0]) {
            return RiskLevel.L3_RESTRICT_FEATURE;
        }
        if (score >= levelBounds[1]) {
            return RiskLevel.L2_THROTTLE;
        }
        if (score >= levelBounds[2]) {
            return RiskLevel.L1_OBSERVE;
        }
        return RiskLevel.L0_NORMAL;
    }
}
