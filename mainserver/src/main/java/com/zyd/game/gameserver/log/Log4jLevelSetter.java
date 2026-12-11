package com.zyd.game.gameserver.log;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.config.Configurator;

/**
 * {@link EnvLogLevelBridge.Setter} 的 log4j2 实现。
 *
 * <p>为什么用 {@code Configurator} 而不是重新加载配置文件：重载会重建 appender 与队列，
 * 短暂丢日志；{@code setLevel} 只改一个 logger 的级别，是运维真正想要的「热更」。
 *
 * <p>根 logger 走 {@link Configurator#setRootLevel(Level)}：log4j 里根 logger 的名字是空串，
 * 用 {@code setLevel("")} 在部分版本上会被当成「名为空串的普通 logger」。
 *
 * <p><b>并发</b>：无状态，可共享。
 */
public final class Log4jLevelSetter implements EnvLogLevelBridge.Setter {

    /** 无状态的单例。 */
    public static final Log4jLevelSetter INSTANCE = new Log4jLevelSetter();

    private Log4jLevelSetter() {
    }

    @Override
    public void setLevel(String loggerName, String level) {
        Level parsed = Level.toLevel(level, null);
        if (parsed == null) {
            // 桥已按白名单校验过；到这里说明两处白名单漂移了，响亮失败而不是静默降级。
            throw new IllegalArgumentException("未知日志级别：" + level);
        }
        if (loggerName == null || loggerName.isEmpty()) {
            Configurator.setRootLevel(parsed);
        } else {
            Configurator.setLevel(loggerName, parsed);
        }
    }
}
