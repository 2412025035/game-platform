package com.zyd.game.rpc.match;

/**
 * 转发一条房间内命令到跨服房间单元（{@code 2_2} 离开、{@code 2_3} 准备、{@code 2_4} 再来一局、
 * {@code 3_*} 游戏内命令）。
 *
 * <p><b>为什么用一个通用信封</b>：这些命令的语义与载荷格式归房间框架 / 游戏插件定义，
 * 房间契约只负责「按 (roomId, userId) 把已编码的原命令投给房间 actor」。每加一个游戏命令
 * 不必再加一个 RPC 方法。
 *
 * @param requestId  调用方生成的幂等 id
 * @param userId     玩家 id
 * @param roomId     目标房号
 * @param cmd        原始上行命令字（如 {@code 2_3} / {@code 3_0}）
 * @param payload    原始请求消息的 protobuf 字节；{@code 2_2}/{@code 2_3}/{@code 2_4} 可为空
 * @param leaseEpoch 调用方路由表里的 ownerEpoch；{@code 0} = 不校验
 */
public record RoomCommandRequest(String requestId, long userId, String roomId, String cmd, byte[] payload,
                                 long leaseEpoch) {
}
