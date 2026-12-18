package com.zyd.game.misc.room.core;

/**
 * 一个座位的不可变快照（给插件与推送投影用）。
 *
 * @param index          座位号，{@code 0..maxSeats-1}
 * @param userId         玩家 id；空座为 {@code 0}
 * @param state          座位状态
 * @param offlineSinceMs 断线时刻（epoch 毫秒）；非离线状态为 {@code 0}
 */
public record Seat(int index, long userId, SeatState state, long offlineSinceMs) {

    /** 空座。 */
    public static Seat empty(int index) {
        return new Seat(index, 0L, SeatState.EMPTY, 0L);
    }

    /** 是否坐着一名玩家（含离线与托管）。 */
    public boolean seated() {
        return state.seated();
    }
}
