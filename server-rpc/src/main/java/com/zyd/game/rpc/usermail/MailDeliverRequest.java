package com.zyd.game.rpc.usermail;

/**
 * 跨服 → 游戏服的<b>邮件投递请求</b>（设计 §7.2 通道 A）。
 *
 * <p><b>为什么附件是文本而不是结构体</b>：附件格式已经由 {@code misc.mail.MailAttachments}
 * 统一定义（{@code type:defineId:amount;...}，与 GM 发放同一种写法）。这里再定义一套结构
 * 只会多一处「两边解析不一致」的机会。
 *
 * @param userId         收件人
 * @param sourceCommandId <b>确定性幂等键</b>（{@code cross:<purpose>:<period>:<biz>:<userId>}）：
 *                        重试必须复用同一个；换一个就等于允许重复发奖
 * @param mailType       {@code SYSTEM} / {@code ACTIVITY} / {@code COMPENSATION}
 * @param title          标题（纯文本）
 * @param body           正文（纯文本）
 * @param attachments    附件文本（规范化，可为空串）
 * @param expireAtMs     过期时刻；{@code 0} = 用该类型的默认时长
 */
public record MailDeliverRequest(long userId, String sourceCommandId, String mailType, String title, String body,
                                 String attachments, long expireAtMs) {

    public MailDeliverRequest {
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        if (sourceCommandId == null || sourceCommandId.isBlank()) {
            throw new IllegalArgumentException("sourceCommandId 不能为空：投递必须能判重");
        }
        if (mailType == null || mailType.isBlank()) {
            throw new IllegalArgumentException("mailType 不能为空");
        }
        if (title == null) {
            throw new IllegalArgumentException("title 不能为 null（无标题的邮件在列表里无法识别）");
        }
        body = body == null ? "" : body;
        attachments = attachments == null ? "" : attachments;
        if (expireAtMs < 0) {
            throw new IllegalArgumentException("expireAtMs 不能为负：" + expireAtMs);
        }
    }
}
