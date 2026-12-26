package com.zyd.game.misc.room.core;

/**
 * 框架与插件共用的超时种类名（计时器的 {@code kind} 字符串）。
 *
 * <p>用字符串而不是枚举：每款游戏自己的计时语义（叫分、出牌、抢地主……）由插件定义，
 * 框架不应该为它们开枚举。框架只认识下面几个，并且<b>只有插件计时器的到期会回调
 * {@link GameHandler#onTimeout}</b>：结算、离线宽限、空房回收属于框架维护，
 * 不会以这些 kind 进入插件。
 */
public final class TimeoutKinds {

    /**
     * 结算阶段的等待（再来一局投票 / 倒计时）。占插件计时槽位，框架自己处理。
     */
    public static final String SETTLEMENT = "settlement";

    /**
     * 离线宽限：座位断开后保留多久，超时转托管（设计 §7）。
     *
     * <p>独立于插件计时槽位：断线<b>不</b>打断对局倒计时（设计 §7「游戏计时继续」）。
     */
    public static final String OFFLINE_GRACE = "offlineGrace";

    /**
     * 空房回收：所有在座玩家都不在线（离线或托管）后，再等这么久仍无人回来就解散房间（设计 §7）。
     *
     * <p>同样独立于插件计时槽位；任一座位重连即取消。
     */
    public static final String EMPTY_RECLAIM = "emptyReclaim";

    /**
     * 离线宽限默认值（毫秒）：房型未配置 {@link #OFFLINE_GRACE} 时使用。
     */
    public static final long DEFAULT_OFFLINE_GRACE_MS = 60_000L;

    /**
     * 空房回收默认值（毫秒）：房型未配置 {@link #EMPTY_RECLAIM} 时使用。
     */
    public static final long DEFAULT_EMPTY_RECLAIM_MS = 300_000L;

    private TimeoutKinds() {
    }
}
