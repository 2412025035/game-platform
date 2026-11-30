package com.zyd.game.misc.mail;

import java.util.List;

/**
 * <b>邮件附件的编解码</b>：规范化文本 {@code type:defineId:amount;type:defineId:amount;...}。
 *
 * <p><b>与 {@code gm_item_command.ItemsText} 同款格式</b>（刻意一致）：两边都表示
 * 「一串待发放的物品」，工具与运维只需要学一种格式；两处解析失败时的报错形态也一致。
 *
 * <h2>为什么不用 JSON</h2>
 * 这一列只服务一件事：领取时把「要发什么」原样重建出来。它不需要可扩展结构，
 * 引入序列化库换来的是一组新的失效方式（版本升级、字段改名、未知属性策略）。
 * 种类名受 {@code [a-z][a-z0-9_]*} 约束，所以 {@code :} 与 {@code ;} 是安全分隔符。
 *
 * <h2>为什么解析失败要报错而不是跳过</h2>
 * 这一列只由代码写入。解不出来说明<b>有人手工改过行</b> —— 那时必须指出是哪一段，
 * 而不是「跳过坏项、继续发放剩下的」：后者会让玩家少拿一部分而没人知道。
 *
 * <p><b>并发</b>：无状态，静态方法可并发调用。
 */
public final class MailAttachments {

    private MailAttachments() {
    }

    /**
     * 解析附件文本。
     *
     * @param text 库里的 {@code Attachments} 列；{@code null}/空白 表示无附件
     * @return 附件列表（可能为空）；顺序即文本顺序
     * @throws IllegalStateException 文本被手工改坏（缺段、非数字、数量非正）
     */
    public static List<MailAttachment> parse(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<MailAttachment> result = new java.util.ArrayList<>();
        for (String part : text.split(";", -1)) {
            String[] fields = part.split(":", -1);
            if (fields.length != 3) {
                throw new IllegalStateException("附件文本的段落不是 type:defineId:amount 三段：「" + part
                        + "」（整段：" + text + "）");
            }
            try {
                result.add(new MailAttachment(fields[0], Integer.parseInt(fields[1]),
                        Long.parseLong(fields[2])));
            } catch (NumberFormatException e) {
                throw new IllegalStateException("附件文本里的数字解不出来：「" + part + "」（整段：" + text + "）", e);
            }
        }
        return List.copyOf(result);
    }

    /**
     * 编码。
     *
     * @param attachments 附件；{@code null} 或空表示无附件
     * @return 规范化文本；无附件时返回 {@code null}（库里存 NULL 比存空串更能表达「没有」）
     */
    public static String format(List<MailAttachment> attachments) {
        if (attachments == null || attachments.isEmpty()) {
            return null;
        }
        StringBuilder text = new StringBuilder(attachments.size() * 24);
        for (MailAttachment attachment : attachments) {
            if (text.length() > 0) {
                text.append(';');
            }
            text.append(attachment.type()).append(':').append(attachment.defineId())
                    .append(':').append(attachment.amount());
        }
        return text.toString();
    }
}
