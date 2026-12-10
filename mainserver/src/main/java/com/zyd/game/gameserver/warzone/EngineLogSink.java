package com.zyd.game.gameserver.warzone;

import java.util.Map;
import java.util.Objects;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.engine.api.log.EngineLogger;

/**
 * 把结构化事件写进<b>游戏服自己的日志出口</b>（{@link EngineLogger#defaultLog}）。
 *
 * <p><b>为什么不用 {@code Slf4jLogSink}</b>：那个是给发布进程用的（logger 名固定
 * {@code com.zyd.game.structured}，靠部署方的 appender 抓）。游戏服已经有自己的日志栈
 * （log4j2 + {@code Log4j2StatHelper} 动态改级别），战区事件混进另一条 logger 会让
 * 「一次活动的战区加载情况」散落在两个文件里。
 *
 * <p><b>形状</b>：一行 {@code event=... k=v ...}，与发布侧完全一致 —— 大板按事件名聚合，
 * 不需要为「谁产生的」写两套解析。
 *
 * <p><b>并发</b>：无状态；slf4j 的 {@code Logger} 线程安全。本类由角色的刷新线程与引擎生命周期线程共用。
 */
public final class EngineLogSink implements LogSink {

    @Override
    public void log(LogLevel level, String event, Map<String, Object> fields) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(event, "event");
        String text = Logs.format(event, fields);
        switch (level) {
            case TRACE -> EngineLogger.defaultLog.trace(text);
            case DEBUG -> EngineLogger.defaultLog.debug(text);
            case INFO -> EngineLogger.defaultLog.info(text);
            case WARN -> EngineLogger.defaultLog.warn(text);
            case ERROR -> EngineLogger.defaultLog.error(text);
        }
    }
}
