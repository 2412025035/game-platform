package com.zyd.game.rpc.account;

/**
 * 用户解析应答。
 *
 * @param userId     用户 id
 * @param created    本次是否新建（新角色）
 * @param zoneId     有效区服：合服后可能与请求不同，客户端必须用这个值去连
 * @param zoneUnitId 所属合服单元 id（写登录位置值需要它）
 */
public record UserResolveReply(long userId, boolean created, int zoneId, int zoneUnitId) {
}
