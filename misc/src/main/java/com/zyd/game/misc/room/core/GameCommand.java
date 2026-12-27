package com.zyd.game.misc.room.core;

/**
 * 从客户端转发进房间的一条游戏命令。
 *
 * <p><b>负载是不透明的协议字节</b>：通用层（{@code RoomManager} / 跨服 {@code RoomUnit}）
 * 不解析游戏内命令，只把 {@code cmd} 与 {@code payload} 原样交给 {@link GameHandler}；
 * 由插件自己按协议描述符解析。本地与跨服两条路径使用同一份表示，插件无需分支。
 *
 * @param userId  发送者
 * @param cmd     游戏协议 cmd（如 {@code 3_1}）
 * @param payload 请求消息的 protobuf 字节；没有负载时为长度 0 的数组（不为 {@code null}）
 */
public record GameCommand(long userId, String cmd, byte[] payload) {

    public GameCommand {
        if (cmd == null || cmd.isBlank()) {
            throw new IllegalArgumentException("cmd 不能为空");
        }
        payload = payload == null ? new byte[0] : payload;
    }
}
