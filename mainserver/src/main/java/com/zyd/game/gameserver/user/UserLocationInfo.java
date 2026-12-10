package com.zyd.game.gameserver.user;

import java.io.Serializable;

/** 用户上一次/当前登录位置（离线缓存判「同机复用」用）。 */
public class UserLocationInfo implements Serializable {
    private static final long serialVersionUID = -7028304378409422839L;
    final Integer currentLoginZoneId;
    final Integer preLoginZoneId;
    final String preLoginMachineIdentifier;

    public UserLocationInfo(Integer currentLoginZoneId, Integer preLoginZoneId, String preLoginMachineIdentifier) {
        this.currentLoginZoneId = currentLoginZoneId;
        this.preLoginZoneId = preLoginZoneId;
        this.preLoginMachineIdentifier = preLoginMachineIdentifier;
    }

    public static String getCurrentUserLocation() {
        return HostPortConfig.INSTANCE.getHostPort();
    }
}
