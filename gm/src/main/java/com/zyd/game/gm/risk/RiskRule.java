package com.zyd.game.gm.risk;

import com.zyd.game.risk.RiskPolicy;

/**
 * <b>一条决策规则（纯函数）</b>：证据 + 策略 → 档位。
 *
 * <h2>为什么规则只返回值、不碰 IO</h2>
 * 规则要能被单测穷举、能在决策线程里跑很多次、能被游戏方放心扩展。
 * 需要外部状态（玩家资产、好友关系）时，先由证据来源取成 {@link RiskEvidence} 的字段，
 * 规则本身只读参数。
 *
 * <h2>组合方式</h2>
 * 最终档位是 {@link RiskRuleSet} 里所有规则的最大值（L0..L5，永不 L6）：
 * 一条规则说「有问题」就够了，不需要其他规则同意。
 */
public interface RiskRule {

    /** 规则名（进证据摘要与日志；必须是稳定的短名）。 */
    String name();

    /**
     * 评估。
     *
     * @param evidence 证据（非空）
     * @param policy   当前策略（阈值可能来自每款游戏的配置文件）
     * @return 档位；{@link RiskLevel#L0} = 这条规则没有意见
     */
    RiskLevel evaluate(RiskEvidence evidence, RiskPolicy policy);
}
