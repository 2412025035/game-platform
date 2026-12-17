package com.zyd.game.risk;

import java.util.List;

/**
 * <b>一次评分结果</b>。
 *
 * @param score   分数（&gt;= 0）
 * @param level   由分数映射出的档位
 * @param reasons 命中的规则名（排查与日志用；<b>不下发给客户端</b>）
 */
public record RiskScore(int score, RiskLevel level, List<String> reasons) {

    public RiskScore {
        if (score < 0) {
            throw new IllegalArgumentException("score 不能为负：" + score);
        }
        level = level == null ? RiskLevel.L0_NORMAL : level;
        reasons = reasons == null ? List.of() : List.copyOf(reasons);
    }

    /** 无风险。 */
    public static RiskScore none() {
        return new RiskScore(0, RiskLevel.L0_NORMAL, List.of());
    }
}
