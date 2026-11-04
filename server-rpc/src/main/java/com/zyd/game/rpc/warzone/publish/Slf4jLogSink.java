package com.zyd.game.rpc.warzone.publish;

import java.util.Map;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;

/**
 * <b>{@link LogSink} 的 slf4j 实现</b>：把结构化日志写成一行规范文本，交给日志框架去落盘/采集。
 *
 * <p><b>定位</b>：组合根可以直接用它，不必自己写适配器。行的形状由 {@link Logs#format(String, Map)} 决定
 * （{@code event=warzone.tick nowMs=... decisions=1 ...}），本类只负责「级别怎么映射、什么时候不输出」。
 *
 * <p><b>为什么 logger 名固定成一个常量而不是按类取</b>：这个 sink 会被调度线程、角色启动/关闭、
 * 将来的 GM 与游戏服共用。按类取（{@code getClass()}）会让同一条曲线按调用点分裂成好几个 logger 名，
 * 大板侧还要再做一次合并 —— 而聚合键本来就该是事件名，不是类名。
 *
 * <p><b>为什么先判级别再格式化</b>：{@link Logs#format} 要遍历字段、给含空格/引号的值加引号转义。
 * 生产上 DEBUG 通常是关的，先判一下就不必为不会输出的那条付这个代价
 * （用例 {@code Slf4jLogSinkTest} 用「值的 toString 不该被调用」钉住这一点）。
 *
 * <p><b>并发</b>：无状态；slf4j 的 {@link Logger} 本身线程安全。
 *
 * <p><b>边界（踩到会以为是本类坏了）</b>：slf4j 1.7 在<b>没有绑定</b>时静默落到 NOP logger
 * （只在启动时打一行警告）。所以「日志没出来」先查运行方有没有放绑定
 * （log4j-slf4j-impl / logback / slf4j-simple），不要先怀疑本类或事件名。
 */
public final class Slf4jLogSink implements LogSink {

    /** 全模块共用的 logger 名；改它等于改运维侧「按 logger 抓这条曲线」的配置。 */
    public static final String LOGGER_NAME = "com.zyd.game.structured";

    private final Logger logger;

    /** 用默认 logger 名（{@link #LOGGER_NAME}）。 */
    public Slf4jLogSink() {
        this(LoggerFactory.getLogger(LOGGER_NAME));
    }

    /** 指定 logger（用例注入替身用；生产用无参构造）。 */
    public Slf4jLogSink(Logger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    @Override
    public void log(LogLevel level, String event, Map<String, Object> fields) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(event, "event");
        if (!isEnabled(level)) {
            return;
        }
        String text = Logs.format(event, fields);
        switch (level) {
            case TRACE -> logger.trace(text);
            case DEBUG -> logger.debug(text);
            case INFO -> logger.info(text);
            case WARN -> logger.warn(text);
            case ERROR -> logger.error(text);
        }
    }

    private boolean isEnabled(LogLevel level) {
        return switch (level) {
            case TRACE -> logger.isTraceEnabled();
            case DEBUG -> logger.isDebugEnabled();
            case INFO -> logger.isInfoEnabled();
            case WARN -> logger.isWarnEnabled();
            case ERROR -> logger.isErrorEnabled();
        };
    }
}
