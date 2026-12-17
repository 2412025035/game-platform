package com.zyd.game.risk;

/**
 * <b>风控处置档位</b>：从「无感」到「封禁」的阶梯。
 *
 * <p><b>为什么不直接封号</b>：SLG 玩家挂机时间长、行为天然规律，误判成本高。
 * 触发风控默认落在 {@link #L2_THROTTLE}（限频），玩家仍能正常游玩，只是操作变慢；
 * 只有高分、人工确认后才走到 {@link #L5_REVIEW} / {@link #L6_BAN}。
 *
 * <p><b>各档由谁执行</b>：
 * <ul>
 *   <li>{@link #L2_THROTTLE} —— {@link ThrottleService}（本包，本地快速判断）；</li>
 *   <li>{@link #L3_RESTRICT_FEATURE} 及以上 —— 交易/联盟/排行榜等业务模块读处置结果自行限制；</li>
 *   <li>{@link #L5_REVIEW} / {@link #L6_BAN} —— 运营后台与人工审核，不在指令热路径上。</li>
 * </ul>
 */
public enum RiskLevel {

    /** 正常。 */
    L0_NORMAL,

    /** 观察：只记录、不限制。 */
    L1_OBSERVE,

    /** 限频：对高频指令加令牌桶，默认落点。 */
    L2_THROTTLE,

    /** 限功能：限交易/联盟/排行榜/领奖，保留核心玩法。 */
    L3_RESTRICT_FEATURE,

    /** 挑战：弹验证、强制重登。 */
    L4_CHALLENGE,

    /** 人工审核：可临时冻结。 */
    L5_REVIEW,

    /** 封禁：最后手段。 */
    L6_BAN;

    /** 至少需要限频的档位（{@code >= L2}）。 */
    public boolean atLeastThrottle() {
        return ordinal() >= L2_THROTTLE.ordinal();
    }
}
