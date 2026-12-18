package com.zyd.game.misc.room.core;

/**
 * 框架与插件共用的超时种类名（计时器的 {@code kind} 字符串）。
 *
 * <p>用字符串而不是枚举：每款游戏自己的计时语义（叫分、出牌、抢地主……）由插件定义，
 * 框架不应该为它们开枚举。框架只认识下面两个。
 */
public final class TimeoutKinds {

    /** 结算阶段的等待（再来一局投票 / 倒计时）。 */
    public static final String SETTLEMENT = "settlement";

    /** 离线宽限（本轮只用于刷新托管标记，见设计 §7）。 */
    public static final String OFFLINE_GRACE = "offlineGrace";

    private TimeoutKinds() {
    }
}
