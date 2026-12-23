package com.zyd.game.misc.room.core;

/**
 * 通用房间的协议命令字（{@code 2_*}，定义见
 * {@code proto/com/zyd/game/gameserver/module/room/room.proto}）。
 *
 * <p>放在 core 而不是某个进程的模块里：游戏服与跨服都要用同一套命令字编码房间投影，
 * 各写一份常量会在改号段时只改到一边。
 */
public final class RoomCommands {

    public static final String CREATE = "2_0";
    public static final String JOIN = "2_1";
    public static final String LEAVE = "2_2";
    public static final String READY = "2_3";
    public static final String NEXT_ROUND = "2_4";
    public static final String MATCH = "2_5";
    public static final String MATCH_CANCEL = "2_6";

    public static final String STATE = "2_100";
    public static final String SETTLEMENT = "2_101";
    public static final String DISMISSED = "2_102";
    public static final String MATCH_RESULT = "2_103";
    public static final String MATCH_ACK = "2_104";

    public static final String ERROR = "2_200";

    private RoomCommands() {
    }
}
