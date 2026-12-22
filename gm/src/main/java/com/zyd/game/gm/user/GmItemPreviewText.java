package com.zyd.game.gm.user;

/**
 * 把所有者预览应答压成 {@code gm_item_command.PreviewResult} 的展示文本（给人看，不参与判重）。
 *
 * <p>为什么不存结构化 JSON：这张表只需要「当时预览说了什么」可读、可追溯；
 * 逐项明细在确认前的页面里已经由预览应答展示过，这里保留一份带数值的摘要足够排障。
 */
final class GmItemPreviewText {

    private GmItemPreviewText() {
    }

    static String of(UserItemPreviewView view) {
        StringBuilder text = new StringBuilder(256);
        text.append("outcome=").append(view.outcome())
                .append("; resultCode=").append(view.resultCode())
                .append("; online=").append(view.online())
                .append("; path=").append(view.deliveryPath())
                .append("; instance=").append(view.cacheInstanceId())
                .append("; revision=").append(view.cacheRevision())
                .append("; digest=").append(view.definitionDigest());
        for (UserItemPreviewView.Row row : view.rows()) {
            text.append('\n').append(row.type()).append(':').append(row.defineId())
                    .append(" requested=").append(row.requested())
                    .append(" current=").append(row.currentAmount())
                    .append(" granted=").append(row.granted())
                    .append(" overflow=").append(row.overflow())
                    .append(" policy=").append(row.policy())
                    .append(" mailed=").append(row.mailed());
            if (row.convertedType() != null && !row.convertedType().isBlank()) {
                text.append(" converted=").append(row.convertedType()).append(':')
                        .append(row.convertedDefineId()).append('x').append(row.convertedAmount())
                        .append(" remainder=").append(row.convertedRemainder());
            }
            if (row.rejected()) {
                text.append(" rejected=").append(row.rejectReason());
            }
        }
        if (!view.mailNotice().isBlank()) {
            text.append("\nnotice=").append(view.mailNotice());
        }
        return text.length() <= GmItemCommand.MAX_PREVIEW_RESULT_CHARS
                ? text.toString()
                : text.substring(0, GmItemCommand.MAX_PREVIEW_RESULT_CHARS);
    }
}
