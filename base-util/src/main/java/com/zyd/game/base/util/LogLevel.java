package com.zyd.game.base.util;

/**
 * 日志级别：<b>与具体日志框架解耦</b>。
 *
 * <p><b>为什么自己定义而不是用 {@code org.slf4j.event.Level}</b>：本模块是<b>零第三方依赖</b>的最底层
 * （只用 {@code java.base}），引一个枚举就把 slf4j 传染给所有上层。而且这里只有五个级别，
 * 映射到 slf4j / log4j2 是一行 {@code switch}，放在组合根的适配器里。
 */
public enum LogLevel {

    TRACE,
    DEBUG,
    INFO,
    WARN,
    ERROR
}
