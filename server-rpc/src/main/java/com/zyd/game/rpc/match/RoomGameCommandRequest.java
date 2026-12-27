package com.zyd.game.rpc.match;

/**
 * 游戏内命令请求（{@code room.gameCommand}）。
 *
 * <p>通用房间契约不认识 {@code gameCmd} 的语义（如 {@code 3_*}）：它只把命令字与不透明
 * protobuf 字节转发给房间的 {@code GameHandler}，由游戏插件自行解析。
 *
 * @param requestId  调用方生成的幂等 id
 * @param userId     玩家 id
 * @param roomId     目标房号
 * @param gameCmd    游戏内命令字（如 {@code 3_0}）
 * @param payload    游戏请求消息的 protobuf 字节
 * @param leaseEpoch 调用方路由表里的 ownerEpoch；{@code 0} = 不校验
 */
public record RoomGameCommandRequest(String requestId, long userId, String roomId, String gameCmd, byte[] payload,
                                     long leaseEpoch) {
}
