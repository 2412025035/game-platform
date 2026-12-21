package com.zyd.game.gm.risk;

/**
 * <b>信任档位</b>：账号是否值得「先信一步」。
 *
 * <p>与 {@code risk} 模块的 {@code TrustTier} 同名是有意的：决策面只消费两态，
 * 不需要把需求方的完整枚举搬过来。评估本身（实名 + 连续登录 + 设备账号数）
 * 属于账号侧，不在这里重写。
 */
public enum TrustTier {

    /** 基础：没有任何一项证据支持可信（默认，保守）。 */
    BASIC,

    /** 可信：已实名、养成稳定、设备账号数正常。 */
    TRUSTED
}
