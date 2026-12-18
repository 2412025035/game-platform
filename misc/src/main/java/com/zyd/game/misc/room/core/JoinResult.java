package com.zyd.game.misc.room.core;

/**
 * 请求加入房间的四种结果。
 */
public enum JoinResult {

    /** 新玩家占到一个空座。 */
    JOINED,

    /** 本来就在房间里（幂等重连 / 重复请求）。 */
    REJOINED,

    /** 房间已满。 */
    ROOM_FULL,

    /** 对局进行中，非在座玩家不能加入。 */
    GAME_IN_PROGRESS
}
