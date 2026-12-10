package com.zyd.game.gameserver.user.record;

import com.zyd.game.gameserver.user.User;

import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.zone.Zone;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.Date;
import java.util.Map;

public class UserMonitorHandle_Login implements UserMonitorLogType.UserMonitorHandle {
    static final String CLIENT_VERSION_KEY = "clientVersion";
    static final String DEVICE_INFO_KEY = "device";
    static final String OS_KEY = "os";
    static final String RECONNECT_KEY = "reconnect";
    private static final String SID_KEY = "sid";

    private String encode(String s) throws UnsupportedEncodingException {
        return URLEncoder.encode(s, "utf-8");
    }

    @Override
    public UserMonitorLogBean[] handle(User user, Map<String, String> paramMap) {
        try {
            Zone zone = user.getZone();
            //
            String clientVersion = paramMap.get(CLIENT_VERSION_KEY);
            clientVersion = (clientVersion == null) ? "" : (clientVersion.length() > 20 ? clientVersion.substring(0, 20) : clientVersion);
            clientVersion = encode(clientVersion);
            //
            String deviceInfo = paramMap.get(DEVICE_INFO_KEY);
            deviceInfo = (deviceInfo == null) ? "" : (deviceInfo.length() > 200 ? deviceInfo.substring(0, 200) : deviceInfo);
            deviceInfo = encode(deviceInfo);
            //
            String os = paramMap.get(OS_KEY);
            os = (os == null) ? "" : (os.length() > 100 ? os.substring(0, 100) : os);
            os = encode(os);
            //
            String reconnect = paramMap.get(RECONNECT_KEY);
            reconnect = reconnect == null ? "false" : reconnect;
            StringBuilder sb = new StringBuilder();
            UserMonitorLogType.UserMonitorHandle.construct(sb, SID_KEY, user.getSessionIdKey());
            UserMonitorLogType.UserMonitorHandle.construct(sb, RECONNECT_KEY, reconnect);
            UserMonitorLogType.UserMonitorHandle.construct(sb, CLIENT_VERSION_KEY, clientVersion);
            UserMonitorLogType.UserMonitorHandle.construct(sb, DEVICE_INFO_KEY, deviceInfo);
            UserMonitorLogType.UserMonitorHandle.construct(sb, OS_KEY, os);
            String opContent = sb.toString();
            Date logTime = new Date();
            UserMonitorLogBean bean = new UserMonitorLogBean(user.getId(), zone.getZoneId(), user.getIP(), logTime, UserMonitorLogType.LOGIN.typeId, opContent);
            return new UserMonitorLogBean[]{bean};
        } catch (Throwable t) {
            MainLogger.defaultLog.error("<UserMonitorHandle_Login> log user login error! userId={}", user.getIdKey(), t);
            return new UserMonitorLogBean[0];
        }
    }

}
