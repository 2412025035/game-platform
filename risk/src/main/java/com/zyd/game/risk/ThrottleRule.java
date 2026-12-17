package com.zyd.game.risk;

/**
 * <b>一条指令的限频规则</b>：令牌桶的容量与补充速率（均为「风险系数 1.0」时的基准值）。
 *
 * <p>实际生效值 = 基准值 × 当前档位的衰减系数（见 {@link ThrottleConfig#decayFactor(RiskLevel)}），
 * 所以规则表里只写正常玩家的额度，风险升级时自动收紧。
 *
 * @param capacity        桶容量（允许的瞬时突发）
 * @param refillPerSecond 每秒补充的令牌数
 */
public record ThrottleRule(int capacity, double refillPerSecond) {

    public ThrottleRule {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity 必须为正：" + capacity);
        }
        if (!(refillPerSecond > 0)) {
            throw new IllegalArgumentException("refillPerSecond 必须为正：" + refillPerSecond);
        }
    }
}
