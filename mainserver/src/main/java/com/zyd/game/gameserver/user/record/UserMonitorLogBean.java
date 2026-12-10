package com.zyd.game.gameserver.user.record;

import com.zyd.game.gameserver.user.User;

import java.util.Date;

public class UserMonitorLogBean {
    final long userId;
    final int zoneId;
    final String ip;
    final Date logTime;
    final int typeId;
    final String content;

    public UserMonitorLogBean(long userId, int zoneId, String ip, Date logTime, int typeId, String content) {
        this.userId = userId;
        this.zoneId = zoneId;
        this.ip = ip;
        this.logTime = logTime;
        this.typeId = typeId;
        this.content = content;
    }
}
