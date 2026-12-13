package com.zyd.game.misc.mail.broadcast;

import java.util.List;

import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailType;

/** 一条不按玩家复制的全服/区服邮件模板。 */
public record MailBroadcast(long broadcastId, String operator, String idempotencyKey, String payloadDigest,
                            MailBroadcastScope scopeType, Long scopeId, boolean includeFuture,
                            MailType type, String title, String body, List<MailAttachment> attachments,
                            String reason, long createdAtMs, long expireAtMs, boolean terminated,
                            Long terminatedAtMs, List<Integer> originZoneIds) {

    public MailBroadcast {
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
        originZoneIds = originZoneIds == null ? List.of() : List.copyOf(originZoneIds);
    }

    public long virtualMailId() {
        return -broadcastId;
    }

    public boolean activeAt(long nowMs) {
        return !terminated && nowMs < expireAtMs;
    }

    public boolean coversOriginZone(int originZoneId) {
        return scopeType == MailBroadcastScope.ALL || originZoneIds.contains(originZoneId);
    }

    public String claimCommandId(long userId) {
        return "broadcast:" + broadcastId + ":" + userId;
    }
}
