package com.zyd.game.risk;

import java.util.Map;

/**
 * <b>限频配置</b>：指令 → 规则，外加各风险档位的衰减系数。
 *
 * <p><b>为什么是「基准规则 + 衰减系数」而不是每个档位一条规则</b>：档位只有 7 个，
 * 指令会不断增加；写 7 份规则既难维护，也容易出现档位之间互相矛盾。
 * 一条基准规则配一张衰减表，调档位只改一处。
 *
 * <p><b>未知指令怎么办</b>：没有规则时返回 {@code null}，调用方按「放行」处理（fail-open）——
 * 风控是附加保护，不能因为漏配一条指令就让玩家不能操作。
 *
 * @param rules       指令 key → 基准规则
 * @param defaultRule 兜底规则；{@code null} 表示未知指令不限频
 * @param levelFactors 档位 → 衰减系数（0~1）
 */
public record ThrottleConfig(Map<String, ThrottleRule> rules, ThrottleRule defaultRule,
                             Map<RiskLevel, Double> levelFactors) {

    /** 默认衰减表：L2 为一半额度，风险越高越少；封禁由封禁系统执行，这里保留最低额度。 */
    private static final Map<RiskLevel, Double> DEFAULT_FACTORS = Map.of(
            RiskLevel.L0_NORMAL, 1.0,
            RiskLevel.L1_OBSERVE, 1.0,
            RiskLevel.L2_THROTTLE, 0.5,
            RiskLevel.L3_RESTRICT_FEATURE, 0.35,
            RiskLevel.L4_CHALLENGE, 0.2,
            RiskLevel.L5_REVIEW, 0.1,
            RiskLevel.L6_BAN, 0.1);

    public ThrottleConfig {
        rules = rules == null ? Map.of() : Map.copyOf(rules);
        levelFactors = levelFactors == null ? DEFAULT_FACTORS : Map.copyOf(levelFactors);
        for (Map.Entry<RiskLevel, Double> e : levelFactors.entrySet()) {
            double factor = e.getValue();
            if (!(factor > 0 && factor <= 1.0)) {
                throw new IllegalArgumentException("衰减系数必须在 (0, 1] 内：" + e.getKey() + "=" + factor);
            }
        }
    }

    /** 只用默认衰减表、不配任何规则的配置（等于不限频）。 */
    public static ThrottleConfig disabled() {
        return new ThrottleConfig(Map.of(), null, DEFAULT_FACTORS);
    }

    /** 某指令的基准规则；没有配置时返回 {@code defaultRule}（可能为 {@code null}）。 */
    public ThrottleRule ruleFor(String cmdKey) {
        ThrottleRule rule = rules.get(cmdKey);
        return rule != null ? rule : defaultRule;
    }

    /** 某档位的衰减系数；未配置的档位按 1.0（不收紧）。 */
    public double decayFactor(RiskLevel level) {
        return levelFactors.getOrDefault(level, 1.0);
    }
}
