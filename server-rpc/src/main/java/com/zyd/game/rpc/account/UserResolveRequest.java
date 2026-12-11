package com.zyd.game.rpc.account;

/**
 * 用户解析请求：{@code user.resolveOrCreate}。
 *
 * @param accountId 账号 id（由 {@code account.resolveOrCreate} 得到）
 * @param zoneId    目标区服（合服重定向由服务端按目录处理，返回值里是有效值）
 */
public record UserResolveRequest(long accountId, int zoneId) {
}
