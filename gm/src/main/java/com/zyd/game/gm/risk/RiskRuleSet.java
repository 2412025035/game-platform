package com.zyd.game.gm.risk;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.risk.RiskPolicy;

/**
 * <b>规则集</b>：内核默认规则 + 游戏/部署方注册的额外规则。
 *
 * <h2>合成</h2>
 * 最终档位 = 所有规则的最大值，并收集每条规则给出的理由（规则名）。
 * L0 规则不产生理由。永不产生 L6：{@link RiskLevel} 里就不存在 L6，
 * 封禁只能由人处理审核线索后决定。
 *
 * <h2>为什么同名规则后者覆盖前者</h2>
 * 部署方要能「换掉默认规则」而不改内核：用同名规则注册即可覆盖；
 * 顺序由插入顺序决定，输出稳定（便于 diff 与断言）。
 *
 * <p><b>并发</b>：不可变，纯函数。
 */
public final class RiskRuleSet {

    private final Map<String, RiskRule> rules;

    private RiskRuleSet(Map<String, RiskRule> rules) {
        // 用 LinkedHashMap 保序（Map.copyOf 不保证迭代顺序，理由列表会乱）。
        this.rules = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(rules));
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 内核默认：现有 {@link RiskDecisionRules} 一条规则 + 结构守卫。 */
    public static RiskRuleSet defaults() {
        return builder()
                .add(new EvidenceThresholdRule())
                .add(new NoAutoBanRule())
                .build();
    }

    /**
     * 逐条求值并合并。
     *
     * @param evidence 证据（非空）
     * @param policy   策略（阈值等；{@code null} 用默认）
     * @return 最高档位与理由
     */
    public Verdict evaluate(RiskEvidence evidence, RiskPolicy policy) {
        if (evidence == null) {
            throw new IllegalArgumentException("evidence 不能为空");
        }
        RiskPolicy p = policy == null ? RiskPolicy.defaults() : policy;
        RiskLevel level = RiskLevel.L0;
        List<String> reasons = new ArrayList<>(4);
        for (RiskRule rule : rules.values()) {
            RiskLevel ruleLevel = rule.evaluate(evidence, p);
            if (ruleLevel == null || ruleLevel == RiskLevel.L0) {
                continue;
            }
            reasons.add(rule.name());
            if (ruleLevel.compareTo(level) > 0) {
                level = ruleLevel;
            }
        }
        return new Verdict(level, reasons);
    }

    /** 已注册的规则名（按执行顺序）。 */
    public List<String> names() {
        return List.copyOf(rules.keySet());
    }

    /** 合并结果。 */
    public record Verdict(RiskLevel level, List<String> reasons) {

        public Verdict {
            level = level == null ? RiskLevel.L0 : level;
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
        }

        public boolean needsReview() {
            return level == RiskLevel.L5;
        }
    }

    /** 构造器。 */
    public static final class Builder {

        private final Map<String, RiskRule> rules = new LinkedHashMap<>();

        private Builder() {
        }

        /** 注册（同名覆盖）。 */
        public Builder add(RiskRule rule) {
            if (rule == null || rule.name() == null || rule.name().isBlank()) {
                throw new IllegalArgumentException("规则与规则名不能为空");
            }
            rules.put(rule.name(), rule);
            return this;
        }

        /** 批量注册。 */
        public Builder addAll(List<? extends RiskRule> rules) {
            if (rules != null) {
                rules.forEach(this::add);
            }
            return this;
        }

        /** 移除一条（部署方关闭默认规则）。 */
        public Builder remove(String name) {
            rules.remove(name);
            return this;
        }

        public RiskRuleSet build() {
            if (rules.isEmpty()) {
                throw new IllegalArgumentException("规则集不能为空");
            }
            return new RiskRuleSet(new LinkedHashMap<>(rules));
        }
    }

    /**
     * 默认规则：把 {@link RiskDecisionRules} 的结论换算成档位。
     *
     * <p>它就是现有逻辑本身，只是包了一层接口；阈值来自传入的策略
     * （{@link RiskPolicy}），结论、命中名、信任降档的行为都与改造前完全一致。
     */
    public static final class EvidenceThresholdRule implements RiskRule {

        @Override
        public String name() {
            return "evidence-thresholds";
        }

        @Override
        public RiskLevel evaluate(RiskEvidence evidence, RiskPolicy policy) {
            RiskPolicy p = policy == null ? RiskPolicy.defaults() : policy;
            RiskPolicy.Thresholds t = p.thresholds();
            return new RiskDecisionRules(new RiskDecisionRules.Thresholds(t.accountsForL5(),
                    t.loginFailuresForL4(), t.throttleHitsForL4(), t.gateRejectsForL4(),
                    t.maxRepeatForL5(), t.minIntervalMsForL4())).decide(evidence).level();
        }
    }

    /**
     * 结构守卫：说明「规则不产生封禁」这条不变量。
     *
     * <p>总是返回 L0：它的价值是让不变量在代码里可见，并作为回归的锚点
     * （若将来有人给 {@link RiskLevel} 加了 L6，合并逻辑必须重新审）。
     */
    public static final class NoAutoBanRule implements RiskRule {

        @Override
        public String name() {
            return "no-auto-ban";
        }

        @Override
        public RiskLevel evaluate(RiskEvidence evidence, RiskPolicy policy) {
            return RiskLevel.L0;
        }
    }
}
