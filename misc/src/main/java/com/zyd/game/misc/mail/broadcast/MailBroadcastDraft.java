package com.zyd.game.misc.mail.broadcast;

import java.util.List;

import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailType;

/** 创建广播模板的完整意图；originZoneIds 是 GM 解析并冻结后的原始区集合。 */
public record MailBroadcastDraft(String idempotencyKey, String payloadDigest,
                                 MailBroadcastScope scopeType, Long scopeId,
                                 List<Integer> originZoneIds, boolean includeFuture,
                                 MailType type, String title, String body,
                                 List<MailAttachment> attachments, String reason,
                                 long createdAtMs, long expireAtMs) {

    public MailBroadcastDraft {
        originZoneIds = originZoneIds == null ? List.of() : List.copyOf(originZoneIds);
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
    }
}
