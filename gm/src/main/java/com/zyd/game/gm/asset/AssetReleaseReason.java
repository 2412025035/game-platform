package com.zyd.game.gm.asset;

/**
 * 发布操作被拒绝的原因（带一个稳定的机器可读码，前端按码显示文案）。
 */
public enum AssetReleaseReason {
    /** 发布目录不存在或读不到清单。 */
    NOT_FOUND,
    /** 组名 / buildId 形态非法，或带路径穿越。 */
    BAD_INPUT,
    /** 源组没有清单。 */
    SOURCE_EMPTY,
    /** 目标组已有内容但与源不同：拒绝静默覆盖，要求显式 force。 */
    CONFLICT,
    /** 目标组已经是这个 buildId（无操作）。 */
    UNCHANGED
}
