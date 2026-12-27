package com.zyd.game.rpc.match;

/**
 * 房间语义操作（leave / ready / nextRound / gameCommand）的受理结果。
 *
 * @param accepted   是否已受理（命令收到；游戏规则错误仍走插件自己的 {@code 3_200} 推送）
 * @param resultCode 机器可读结果码（{@code OK} / {@code ROOM_NOT_FOUND} / {@code NOT_OWNER} / …）
 */
public record RoomCommandReply(boolean accepted, String resultCode) {
}
