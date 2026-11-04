package com.zyd.game.base.util;

import java.util.Map;

/**
 * <b>结构化日志的出口</b>：一条日志 = 级别 + 事件名 + 若干字段。
 *
 * <p><b>为什么不是直接调 {@code Logger.info("...")}</b>（2026-11-04 用户要求「抽离公共日志调用，
 * 便于后续接入日志监控大板」）：拼接字符串的日志只有人能读，监控大板要么写正则去猜，
 * 要么每个模块各配一套解析规则。固定成「事件名 + 字段」之后：
 * <ul>
 *   <li>大板按 {@code event} 聚合、按字段过滤（例如 {@code alerts > 0} 直接告警）；</li>
 *   <li>事件名与字段名是<b>契约</b>，改名会让看板静默失效 —— 所以它们集中在调用点旁边，
 *       由 {@link Logs} 校验格式（小写点分命名），不允许随手写；</li>
 *   <li>本模块仍然<b>零第三方依赖</b>：真正的输出（log4j2 / slf4j / 未来某套采集）在组合根实现这个接口。</li>
 * </ul>
 *
 * <p><b>实现必须线程安全且快速返回</b>：它会被业务线程、调度线程、gRPC 线程同时调用；
 * 做网络调用或阻塞 IO 会把整条调用链拖慢（这也是把「输出」与「决策」分开的原因）。
 */
public interface LogSink {

    /**
     * 记一条结构化日志。
     *
     * @param level  级别（由实现映射到具体框架）
     * @param event  事件名，必须符合 {@link Logs#checkEvent(String)} 的格式（例如 {@code warzone.tick}）
     * @param fields 字段（键有序；值可以为 {@code null}，会被记成 {@code null} 而不是丢掉）
     */
    void log(LogLevel level, String event, Map<String, Object> fields);
}
