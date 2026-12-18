package com.zyd.game.misc.room.core;

/**
 * 座位状态。
 *
 * <pre>
 * EMPTY ◄── 离开 / 释放 ── OCCUPIED ──准备──► READY
 *                            │  ▲
 *                        断线│  │重连
 *                            ▼  │
 *                          OFFLINE ──超过宽限──► TRUSTEE
 * </pre>
 *
 * <p>对局中 {@link #OFFLINE} / {@link #TRUSTEE} 的座位不释放，直到本局结算
 * （见设计 §2.3、§7）。
 */
public enum SeatState {

    /** 空座。 */
    EMPTY,

    /** 有人、未准备。 */
    OCCUPIED,

    /** 有人、已准备。 */
    READY,

    /** 对局中断线，仍在宽限期内。 */
    OFFLINE,

    /** 宽限期已过，由插件给出的默认操作代打。 */
    TRUSTEE;

    /** 是否坐着一名玩家（含离线与托管）。 */
    public boolean seated() {
        return this != EMPTY;
    }
}
