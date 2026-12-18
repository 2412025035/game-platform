package com.zyd.game.risk;

/**
 * <b>IP 风险评估结论</b>：一个地址的类别，以及据此建议的验证等级。
 *
 * <p>它只是<b>建议</b>：执行点（登录网关）决定是否真的拦截，
 * 并且必须允许白名单 / 压测跳过。
 *
 * @param kind      号段类别
 * @param level     建议的风险档位（最高只到 {@link RiskLevel#L4_CHALLENGE}：
 *                  IP 永远不能单独构成封禁）
 * @param label     命中的号段标签（可空）
 * @param reason    一句话原因（日志与审计用，不暴露给玩家）
 */
public record IpRisk(IpRangeKind kind, RiskLevel level, String label, String reason) {

    public IpRisk {
        label = label == null ? "" : label;
        reason = reason == null ? "" : reason;
    }

    /** 无需额外动作。 */
    public static IpRisk clean() {
        return new IpRisk(IpRangeKind.PUBLIC, RiskLevel.L0_NORMAL, "", "public");
    }

    /** 是否需要人机校验（{@code >= L4}）。 */
    public boolean requiresChallenge() {
        return level.ordinal() >= RiskLevel.L4_CHALLENGE.ordinal();
    }
}
