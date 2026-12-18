package com.zyd.game.misc.room.core;

/**
 * 房间框架的错误码（下行 {@code 2_200 RoomErrorNotify} 的 {@code resultConst}）。
 *
 * <p>号段约定沿用仓库既有做法：本文件里连续分配，已发布的 id 不重用。
 * 具体区间可在 {@code mainserver/docs/result-codes.md} 登记时再调整。
 */
public final class RoomResultConst {

    /** 房间不存在或已解散。 */
    public static final int ROOM_NOT_FOUND = 1;
    /** 房间已满。 */
    public static final int ROOM_FULL = 2;
    /** 对局进行中，不能加入。 */
    public static final int GAME_IN_PROGRESS = 3;
    /** 不在房间内。 */
    public static final int NOT_IN_ROOM = 4;
    /** 当前阶段不允许该操作。 */
    public static final int ILLEGAL_PHASE = 5;
    /** 该座位不是你的。 */
    public static final int NOT_YOUR_SEAT = 6;
    /** 房间忙（actor mailbox 满 / 运行时关闭）。 */
    public static final int ROOM_BUSY = 7;
    /** 游戏规则拒绝（插件返回的具体错误另见游戏专属错误码）。 */
    public static final int GAME_REJECTED = 8;
    /** 内部错误。 */
    public static final int INTERNAL = 9;

    private RoomResultConst() {
    }
}
