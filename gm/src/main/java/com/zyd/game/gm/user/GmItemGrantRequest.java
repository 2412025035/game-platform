package com.zyd.game.gm.user;

import java.util.List;

/**
 * 发放请求体（{@code POST /api/gm/item-commands}）。
 *
 * <p><b>没有 {@code commandId}、没有 {@code operator}</b>：
 * 命令身份由服务端受理时生成一次（受理前的请求不该能指定身份，否则重试会变成「换一条命令」）；
 * 操作员来自认证会话，不由请求体决定（请求体里的身份不可信）。
 *
 * @param userId 目标用户
 * @param reason 变更原因（{@code ItemChangeReason} 的常量）
 * @param items  物品（至少一项，数量为正）
 */
public record GmItemGrantRequest(long userId, String reason, List<GmItemCommand.Row> items) {
}
