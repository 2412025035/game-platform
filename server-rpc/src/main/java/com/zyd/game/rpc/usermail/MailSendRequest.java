package com.zyd.game.rpc.usermail;

/**
 * GM → 游戏服的指定玩家邮件投递请求。
 *
 * @param requestKey   一次运营提交的稳定请求键；重试不变，服务端与 userId 组成 sourceCommandId
 * @param userId       收件人
 * @param operator     GM 认证会话产生的操作员（由 GM 服务端填入）
 * @param reason       领取时写入物品流水的原因
 * @param mailType     SYSTEM / ACTIVITY / COMPENSATION
 * @param title        标题
 * @param body         正文
 * @param attachments  规范化附件文本
 * @param expireAtMs   绝对过期时刻；必须晚于游戏服当前时间
 */
public record MailSendRequest(String requestKey, long userId, String operator, String reason,
                              String mailType, String title, String body, String attachments,
                              long expireAtMs) {

    public MailSendRequest {
        if (requestKey == null || requestKey.isBlank()) {
            throw new IllegalArgumentException("requestKey 不能为空");
        }
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        if (operator == null || operator.isBlank()) {
            throw new IllegalArgumentException("operator 不能为空");
        }
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason 不能为空");
        }
        if (mailType == null || mailType.isBlank()) {
            throw new IllegalArgumentException("mailType 不能为空");
        }
        if (title == null) {
            throw new IllegalArgumentException("title 不能为 null");
        }
        body = body == null ? "" : body;
        attachments = attachments == null ? "" : attachments;
    }

    /** 同一请求键 + 收件人 = 同一封邮件；多收件人不能共用一个幂等键互相判重。 */
    public String sourceCommandId() {
        return "gm:" + requestKey + ":" + userId;
    }
}
