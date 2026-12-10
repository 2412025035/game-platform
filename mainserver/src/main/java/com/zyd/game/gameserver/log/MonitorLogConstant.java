package com.zyd.game.gameserver.log;

/** 事件监控日志的固定前缀（{@code v=1,type=...}）。 */
public class MonitorLogConstant {
    public static final int EVENT_MONITOR_LOG_TYPE = 1;

    public static void fillMonitorLogPrefix(StringBuilder sb, int type) {
        sb.append("v=1,").append("type=").append(type);
    }

}
