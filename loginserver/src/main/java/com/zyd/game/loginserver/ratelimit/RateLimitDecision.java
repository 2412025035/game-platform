package com.zyd.game.loginserver.ratelimit;

/**
 * 限流三态：放行、要求人机校验、直接拒绝。
 *
 * <p>为什么不是简单的「通过 / 429」：直接拒绝会把「疑似脚本」和「人机校验一下就能继续」的
 * 正常玩家一起挡在门外。中间态让客户端走校验（验证码 / 短信等），通过后继续，
 * 而不是让玩家只看到「请求过于频繁」。
 */
public enum RateLimitDecision {

    /** 正常放行。 */
    ALLOW,

    /** 超出软阈值：要求完成人机校验后再试。 */
    CHALLENGE,

    /** 超出硬阈值：直接拒绝。 */
    REJECT;

    public boolean allowed() {
        return this == ALLOW;
    }
}
