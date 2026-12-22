package com.zyd.game.gm.user;

/**
 * 一次 GM 发放预览的结果（{@code POST /api/gm/item-commands/preview} 的应答）。
 *
 * <p><b>不落库的分支</b>：用户所有者明确业务拒绝（{@code outcome=REJECTED}，例如定义不存在、
 * 一件都发不出去）时返回 {@code confirmable=false}、{@code commandId=null}，只展示原因，
 * 不生成可确认的命令；只有可执行的预览才持久化为 {@code PREVIEW} 状态并带 {@code commandId}。
 *
 * @param commandId      预览草稿的命令 id；{@code confirmable=false} 时为 {@code null}
 * @param confirmable    是否可以调用 confirm 确认执行
 * @param outcome        所有者预览结论（{@code OK} / {@code REJECTED}）
 * @param resultCode     业务结论码
 * @param message        给操作员看的说明
 * @param preview        详细预览（含逐项当前余额、预计实发/溢出/折算与路径）
 * @param previewDigest  预览摘要；确认时必须原样回传
 * @param previewContext 预览时固定下来的所有者上下文（{@code path|instance|revision|digest}）
 * @param createdAtMs    预览创建时刻
 * @param expiresAtMs    预览过期时刻；{@code confirmable=false} 时为 0
 */
public record GmItemPreview(String commandId, boolean confirmable, String outcome, String resultCode,
                            String message, UserItemPreviewView preview, String previewDigest,
                            String previewContext, long createdAtMs, long expiresAtMs) {
}
