package com.zyd.game.gm.appconfig;

/**
 * <b>设置配置的请求体</b>（{@code PUT /api/gm/app-config/{scope}/{group}/{key}}）。
 *
 * <p><b>为什么这里没有操作员字段</b>：操作员来自认证会话。让请求体带操作员等于
 * 「谁都能自称是谁」，而配置行上的 {@code UpdatedBy} 是追责依据。
 *
 * <p><b>为什么 {@code type} 在请求里</b>：同一个键如果允许被改成不同类型（例如从 STRING
 * 改成 BOOL），类型就必须跟着值一起传；不传按 {@code STRING} 处理。
 * 注意它<b>不会</b>让「写错值」蒙混过关 —— 值必须符合声明的类型。
 *
 * @param value           值（字符串原样；空串是合法的 STRING）
 * @param type            {@code STRING/INT/LONG/BOOL}；空 = STRING
 * @param restartRequired 改了是否必须重启才生效（只对 {@code ENV} 有意义；{@code BIZ} 会被忽略）
 * @param reason          为什么改（工单号/说明）；{@code null} 按空串存
 */
public record GmAppConfigRequest(String value, String type, boolean restartRequired, String reason) {
}
