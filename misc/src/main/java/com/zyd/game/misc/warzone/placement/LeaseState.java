package com.zyd.game.misc.warzone.placement;

/**
 * 一个逻辑战区的租约状态。
 *
 * <p><b>三态而不是两态</b>：{@link #MIGRATING} 是「正在交接」的中间态 —— 原主必须继续被识别为
 * 合法持有者（否则它刷库时会被自己判成野主），但新请求应当被拒绝或转发。
 * 把它折进 {@link #ACTIVE} 会让「交接中」的两个进程都认为自己是主。
 */
public enum LeaseState {

    /** 正常持有。 */
    ACTIVE,

    /** 交接中：原主仍在（负责刷库），目标节点尚未接客。 */
    MIGRATING,

    /** 已释放（例如所属战区版本整体下线）。 */
    RELEASED
}
