package com.zyd.game.gm.mail;

import java.util.List;

/**
 * GM 直接投递请求。
 *
 * @param requestKey  本次提交的幂等键；网络重试必须原样复用
 * @param userIds     明确收件人，去重后最多 100 个
 * @param type        邮件类型
 * @param title       标题
 * @param body        正文
 * @param attachments 附件
 * @param reason      领取时写入流水的原因
 * @param expireAtMs  绝对过期时刻；重试必须原样带回，不能由服务端重新推算
 */
public record GmDirectMailRequest(String requestKey, List<Long> userIds, String type, String title,
                                  String body, List<GmMailView.Attachment> attachments, String reason,
                                  Long expireAtMs) {
}
