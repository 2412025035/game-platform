package com.zyd.game.loginserver.api;

/**
 * 角色列表请求；账号只从 loginTicket 解析，额外 accountId 会被严格 JSON 拒绝。
 *
 * @param roleName 可选角色名包含条件；空白等价于不筛选
 * @param zoneId   可选原始区服；0/缺省表示全部区服
 */
public record RoleListRequest(String loginTicket, String roleName, Integer zoneId) {
}
