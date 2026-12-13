package com.zyd.game.rpc.account;

import java.util.Objects;

/**
 * 用户解析应答。
 *
 * @param outcome    {@code OK} 或可预期的区服拒绝；拒绝时不创建用户
 * @param userId     用户 id；拒绝时为 0
 * @param created    本次是否新建（新角色）
 * @param zoneId     <b>当前可连接的有效区服</b>，不是账号映射里的原始注册区号
 * @param zoneUnitId 有效区服所属合服单元
 * @param hostPort   有效区服的客户端 TCP 地址 {@code host:port}
 */
public record UserResolveReply(UserResolveOutcome outcome, long userId, boolean created, int zoneId,
                               int zoneUnitId, String hostPort) {

    public static final int MAX_HOST_PORT_BYTES = 128;

    public UserResolveReply {
        Objects.requireNonNull(outcome, "outcome");
        hostPort = hostPort == null ? "" : hostPort;
        if (outcome == UserResolveOutcome.OK) {
            if (userId <= 0 || zoneId <= 0 || zoneUnitId <= 0 || hostPort.isBlank()) {
                throw new IllegalArgumentException("OK 应答必须带 userId/zoneId/zoneUnitId/hostPort：" + this);
            }
        } else if (userId != 0 || created || zoneId != 0 || zoneUnitId != 0 || !hostPort.isEmpty()) {
            throw new IllegalArgumentException("区服拒绝应答不能携带用户、区服或地址：" + this);
        }
    }

    public static UserResolveReply ok(long userId, boolean created, int effectiveZoneId, int zoneUnitId,
                                       String hostPort) {
        return new UserResolveReply(UserResolveOutcome.OK, userId, created, effectiveZoneId, zoneUnitId, hostPort);
    }

    public static UserResolveReply rejected(UserResolveOutcome outcome) {
        if (outcome == UserResolveOutcome.OK) {
            throw new IllegalArgumentException("rejected 不能用于 OK");
        }
        return new UserResolveReply(outcome, 0L, false, 0, 0, "");
    }
}
