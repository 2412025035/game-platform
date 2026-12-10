package com.zyd.game.gameserver.event;

public class OfflineUserSynEvent {
    public final long userId;

    public OfflineUserSynEvent(long userId) {
        this.userId = userId;
    }
}
