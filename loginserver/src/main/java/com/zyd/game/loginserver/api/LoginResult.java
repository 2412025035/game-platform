package com.zyd.game.loginserver.api;

/**
 * 登录结果。
 *
 * @param accountId    账号 id
 * @param webSessionId 短时凭证（实名等后续接口用它证明「刚登录过」）；<b>不是</b>游戏会话 token
 */
public record LoginResult(long accountId, String webSessionId) {
}
