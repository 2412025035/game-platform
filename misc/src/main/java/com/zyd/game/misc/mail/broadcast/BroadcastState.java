package com.zyd.game.misc.mail.broadcast;

/** 某玩家对某条全服邮件的懒状态；没有数据库行时两个时间均为 null。 */
public record BroadcastState(long userId, long broadcastId, Long readAtMs, Long claimedAtMs,
                             String claimCommandId) {

    public static BroadcastState unread(long userId, long broadcastId) {
        return new BroadcastState(userId, broadcastId, null, null, null);
    }

    public boolean claimed() {
        return claimedAtMs != null;
    }

    public boolean read() {
        return readAtMs != null;
    }

    public String commandId() {
        return claimCommandId == null || claimCommandId.isBlank()
                ? "broadcast:" + broadcastId + ":" + userId : claimCommandId;
    }
}
