package com.zyd.game.gm.mail;

import java.util.List;

/**
 * 发邮件的请求体（{@code POST /api/gm/mails}）。
 *
 * <p><b>没有 {@code operator}</b>：操作员来自认证会话，不由请求体决定（请求体里的身份不可信）。
 * <b>没有 {@code mailId}</b>：id 由服务端生成一次；重试要复用同一个（那正是领取判重的依据）。
 *
 * @param userId      收件人
 * @param type        类型：{@code SYSTEM} / {@code ACTIVITY} / {@code COMPENSATION}
 * @param title       标题
 * @param body        正文（可空）
 * @param attachments 附件；{@code SYSTEM} 允许为空，其余必须带
 * @param reason      变更原因（{@code ItemChangeReason} 常量；领取时写进流水）
 * @param expireAtMs  过期时刻；{@code null} 表示按类型默认（活动 7 天、其余 30 天）
 */
public record GmMailRequest(long userId, String type, String title, String body,
                            List<GmMailView.Attachment> attachments, String reason, Long expireAtMs) {
}
