package com.zyd.game.gameserver.user.record;

import com.zyd.game.gameserver.user.User;

import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.zone.Zone;

import java.util.Date;
import java.util.Map;

public class UserMonitorHandle_Logout implements UserMonitorLogType.UserMonitorHandle {
    static final String REASON_KEY = "reason";
    private static final String SID_KEY = "sid";

    @Override
    public UserMonitorLogBean[] handle(User user, Map<String, String> paramMap) {
        try {
            Zone zone = user.getZone();
            String reason = paramMap.get(REASON_KEY);
            StringBuilder sb = new StringBuilder();
            UserMonitorLogType.UserMonitorHandle.construct(sb, SID_KEY, user.getSessionIdKey());
            UserMonitorLogType.UserMonitorHandle.construct(sb, REASON_KEY, reason);
            String opContent = sb.toString();
            UserMonitorLogBean bean = new UserMonitorLogBean(user.getId(), zone.getZoneId(), user.getIP(), new Date(), UserMonitorLogType.LOGIN_OUT.typeId, opContent);
            return new UserMonitorLogBean[]{bean};
        } catch (Throwable t) {
            MainLogger.defaultLog.error("<UserMonitorHandle_Logout> log user logout error! userId={}", user.getIdKey(), t);
            return new UserMonitorLogBean[0];
        }
    }

}
