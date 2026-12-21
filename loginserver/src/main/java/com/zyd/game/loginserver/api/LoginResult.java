package com.zyd.game.loginserver.api;

/**
 * 渠道登录结果。
 *
 * @param accountId    账号 id（仅用于展示/关联，不作为后续接口的授权凭据）
 * @param loginTicket  选服凭证，5 分钟内可重复使用
 * @param idCardTicket 实名专用一次性凭证，与 loginTicket 不能互换
 * @param firstLogin   本次是否首次创建账号
 * @param hadAuth      是否已有有效实名
 * @param isAdult      当前是否成年；未实名时为 false
 * @param trustTier    信任档位（{@code BASIC} / {@code TRUSTED}）；未启用信任分级时为 {@code null}
 */
public record LoginResult(long accountId, String loginTicket, String idCardTicket, boolean firstLogin,
                          boolean hadAuth, boolean isAdult, String trustTier) {
}
