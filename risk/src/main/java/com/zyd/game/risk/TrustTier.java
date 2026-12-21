package com.zyd.game.risk;

/**
 * <b>账号信任档位</b>：新号默认基础档，满足条件后升到可信档。
 *
 * <p><b>为什么只有两档</b>：档位是给「领奖 / 入盟 / 交易」这种一次性门槛用的，
 * 档位越多，业务侧的组合判断越难维护；真正的细分留给风险评分（{@link RiskLevel}）。
 * 可信不是「不会作弊」，只是「已经付出过正常玩家的最低成本」。
 */
public enum TrustTier {

    /** 基础：新号默认；只能领基础引导奖励，不可进入受限玩法。 */
    BASIC,

    /** 可信：已实名、连续登录达标、且设备上的账号数不异常。 */
    TRUSTED;

    /** 是否可信。 */
    public boolean trusted() {
        return this == TRUSTED;
    }
}
