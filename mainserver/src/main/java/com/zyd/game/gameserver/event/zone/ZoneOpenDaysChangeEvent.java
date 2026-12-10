package com.zyd.game.gameserver.event.zone;

import com.zyd.game.gameserver.event.CommonSynEvent;
import com.zyd.game.gameserver.user.User;

public class ZoneOpenDaysChangeEvent extends CommonSynEvent {
    private final int zoneOpenDay;

    public ZoneOpenDaysChangeEvent(User user,int zoneOpenDay) {
        super(user);
        this.zoneOpenDay = zoneOpenDay;
    }

    public int getZoneOpenDay() {
        return zoneOpenDay;
    }
}
