package com.zyd.game.gm.configparam;

/**
 * <b>设置覆盖的请求体</b>（{@code PUT /api/gm/config-params/{table}/{key}}）。
 *
 * <p><b>为什么这里没有操作员字段</b>：操作员来自认证会话。让请求体带操作员等于
 * 「谁都能自称是谁」，而覆盖表里那一列是追责依据。
 *
 * <p><b>为什么这里没有到期时刻（2026-12-10 删）</b>：覆盖不再自动到期 —— 写进去就一直生效，
 * 直到有人显式撤销。设计「临时覆盖」的代价见 {@code ConfigParamOverride} 的类注释：
 * 同一个键可能同时存在「还没到期的旧覆盖」与「刚写的新覆盖」，谁是当前值要靠时间判断，
 * 出事时第一反应是查时间而不是查人。
 *
 * <p>请求里还带 {@code expireAtMs} 时会被<b>忽略</b>（不报错）：老页面/脚本不会因为多一个字段就失败，
 * 但也不会让它悄悄改变生效时长 —— 那一点在应答里由 {@code overrideAgeMs} 表达。
 *
 * @param value  覆盖值（字符串原样；空串是合法的值）
 * @param reason 为什么改（工单号/说明）；{@code null} 按空串存
 */
public record GmConfigParamRequest(String value, String reason) {
}