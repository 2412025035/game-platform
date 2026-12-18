package com.zyd.game.misc.room.core;

/**
 * 房间阶段。迁移只允许经由
 * {@link Room#transition(RoomPhase, RoomPhase)}（带守卫），非法迁移不改变状态。
 *
 * <pre>
 * WAITING ──满员且全部准备──► STARTING ──插件 onStart 成功──► PLAYING
 *    ▲                                                        │
 *    │                                            插件 endRound()
 *    │                                                        ▼
 *    └────── 结算倒计时 / 全员同意再来一局 ◄────────────── SETTLEMENT
 * </pre>
 *
 * <p>任何阶段都可以迁到 {@link #DISMISSED}（空房、达到最大局数、房主解散）。
 */
public enum RoomPhase {

    /** 等玩家：可加入、离开、准备。 */
    WAITING,

    /** 已满员且全部准备，正在调用插件开局；玩家命令排队，不改变房间。 */
    STARTING,

    /** 对局中：只接受插件定义的游戏命令。 */
    PLAYING,

    /** 本局已结算，等待「再来一局」投票或倒计时。 */
    SETTLEMENT,

    /** 房间已解散，actor 可回收。 */
    DISMISSED
}
