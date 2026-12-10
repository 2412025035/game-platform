package com.zyd.game.gameserver.user.record;

import com.zyd.game.gameserver.user.User;

import java.util.Map;

public enum UserMonitorLogType {
    LOGIN(1, new UserMonitorHandle_Login()),
    LOGIN_OUT(2, new UserMonitorHandle_Logout()),

    ;
    public final int typeId;
    public final UserMonitorHandle monitorHandle;

    UserMonitorLogType(int typeId, UserMonitorHandle monitorHandle) {
        this.typeId = typeId;
        this.monitorHandle = monitorHandle;
    }

    interface UserMonitorHandle {
        UserMonitorLogBean[] handle(User user, Map<String, String> paramMap);

        static void construct(StringBuilder sb, Object key, Object value) {
            if (sb.length() != 0) {
                sb.append('&');
            }
            sb.append(key).append('=').append(value);
        }
    }
}
