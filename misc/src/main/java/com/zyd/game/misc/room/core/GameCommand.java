package com.zyd.game.misc.room.core;

/**
 * 从客户端转发进房间的一条游戏命令。
 *
 * @param userId  发送者
 * @param cmd     游戏协议 cmd（如 {@code 3_1}）
 * @param payload 已解析的消息对象；类型由插件约定（插件负责强转）
 */
public record GameCommand(long userId, String cmd, Object payload) {

    public GameCommand {
        if (cmd == null || cmd.isBlank()) {
            throw new IllegalArgumentException("cmd 不能为空");
        }
    }
}
