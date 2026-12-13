package com.zyd.game.loginserver.api;

/** 角色列表请求；账号只从 loginTicket 解析，额外 accountId 会被严格 JSON 拒绝。 */
public record RoleListRequest(String loginTicket) {
}
