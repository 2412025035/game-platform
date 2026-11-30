package com.zyd.game.gm.configparam;

/**
 * <b>设置覆盖的请求体</b>（{@code PUT /api/gm/config-params/{table}/{key}}）。
 *
 * <p><b>为什么这里没有操作员字段</b>：操作员来自认证会话。让请求体带操作员等于
 * 「谁都能自称是谁」，而覆盖表里那一列是追责依据。
 *
 * @param value      覆盖值（字符串原样；空串是合法的值）
 * @param reason     为什么改（工单号/说明）；{@code null} 按空串存
 * @param expireAtMs 到期时刻（epoch 毫秒）；{@code null} = 用配置的默认值（24 小时）
 */
public record GmConfigParamRequest(String value, String reason, Long expireAtMs) {
}
