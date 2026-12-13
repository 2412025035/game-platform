package com.zyd.game.gm.mail;

import java.util.List;

import com.zyd.game.misc.mail.broadcast.MailBroadcast;

/** 广播模板视图；明确展示冻结的原始区，而不是只显示一个可能变化的单元名。 */
public record GmBroadcastMailView(long broadcastId, String requestKey, String scopeType, Long scopeId,
                                  List<Integer> originZoneIds, boolean includeFuture, String type,
                                  String title, long createdAtMs, long expireAtMs, boolean terminated,
                                  Long terminatedAtMs, String status) {

    public static GmBroadcastMailView of(MailBroadcast b) {
        return new GmBroadcastMailView(b.broadcastId(), b.idempotencyKey(), b.scopeType().name(),
                b.scopeId(), b.originZoneIds(), b.includeFuture(), b.type().name(), b.title(),
                b.createdAtMs(), b.expireAtMs(), b.terminated(), b.terminatedAtMs(),
                b.terminated() ? "TERMINATED" : "ACTIVE");
    }
}
