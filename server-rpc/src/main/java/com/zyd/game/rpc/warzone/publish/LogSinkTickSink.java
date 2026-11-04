package com.zyd.game.rpc.warzone.publish;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.misc.warzone.publish.TickReport;

/**
 * 把调度驱动的结果翻成<b>结构化日志</b>（事件名 + 字段），供监控大板聚合。
 *
 * <p><b>为什么单独一个适配器</b>：驱动只负责节拍，它不该知道「日志往哪打」；
 * 而「打什么字段、用什么事件名」是<b>契约</b>（大板按它聚合），所以要有一处稳定的实现，
 * 不能让每个组合根自己拼字符串 —— 拼法一多，同一条曲线就会断成几条。
 *
 * <p><b>事件名与字段</b>（改这些等于改看板契约，改前先确认大板侧）：
 * <table border="1">
 *   <caption>事件</caption>
 *   <tr><th>事件</th><th>级别</th><th>字段</th></tr>
 *   <tr><td>{@code warzone.tick}</td><td>INFO</td>
 *       <td>{@code nowMs} / {@code decisions} / {@code published} / {@code alerts} / {@code summary}</td></tr>
 *   <tr><td>{@code warzone.tick.alerts}</td><td>WARN</td>
 *       <td>同上 + {@code alertPeriods}（逗号分隔的周期键）</td></tr>
 *   <tr><td>{@code warzone.tick.failed}</td><td>ERROR</td>
 *       <td>{@code nowMs} / {@code error}（异常类名）/ {@code message}</td></tr>
 * </table>
 *
 * <p><b>为什么告警时也发一条 INFO</b>：{@code warzone.tick} 是「节拍曲线」的数据源，
 * 只在无告警时发会让曲线在出问题的那一刻<b>断开</b>——而那正是最需要看它的时候。
 * 告警另发一条 WARN，是为了让告警规则只匹配一个事件名，不必在 INFO 里再写条件。
 *
 * <p><b>并发</b>：无状态（只持有 sink 引用），可被调度线程与手动触发同时调用。
 */
public final class LogSinkTickSink implements PeriodicPublishDriver.TickSink {

    /** 每轮都发：节拍与吞吐曲线。 */
    public static final String EVENT_TICK = "warzone.tick";

    /** 仅在「已过准备截止仍无版本」时发：告警规则只匹配这一个事件名。 */
    public static final String EVENT_ALERTS = "warzone.tick.alerts";

    /** 一轮抛异常时发（驱动已记录计数并继续调度）。 */
    public static final String EVENT_FAILED = "warzone.tick.failed";

    private final LogSink sink;

    public LogSinkTickSink(LogSink sink) {
        this.sink = Objects.requireNonNull(sink, "sink");
    }

    @Override
    public void onTick(TickReport report) {
        Objects.requireNonNull(report, "report");
        List<TickReport.PeriodDecision> alerts = report.alerts();
        Map<String, Object> fields = Logs.fields(
                "nowMs", report.nowMs(),
                "decisions", report.decisions().size(),
                "published", report.publishedAnything(),
                "alerts", alerts.size(),
                "summary", report.summary());
        sink.log(LogLevel.INFO, EVENT_TICK, fields);
        if (!alerts.isEmpty()) {
            sink.log(LogLevel.WARN, EVENT_ALERTS, Logs.fields(
                    "nowMs", report.nowMs(),
                    "alerts", alerts.size(),
                    "alertPeriods", periods(alerts),
                    "summary", report.summary()));
        }
    }

    @Override
    public void onFailure(long nowMs, RuntimeException error) {
        sink.log(LogLevel.ERROR, EVENT_FAILED, Logs.fields(
                "nowMs", nowMs,
                "error", error.getClass().getSimpleName(),
                "message", error.getMessage()));
    }

    private static String periods(List<TickReport.PeriodDecision> alerts) {
        StringJoiner joined = new StringJoiner(",");
        for (TickReport.PeriodDecision decision : alerts) {
            joined.add(decision.periodKey());
        }
        return joined.toString();
    }
}
