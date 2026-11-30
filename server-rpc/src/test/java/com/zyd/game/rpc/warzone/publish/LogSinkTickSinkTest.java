package com.zyd.game.rpc.warzone.publish;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.misc.warzone.publish.TickReport;

/**
 * {@link LogSinkTickSink} 的<b>事件名与字段契约</b>（监控大板按它聚合）。
 *
 * <p>这里断言的是「事件名 / 级别 / 关键字段」而不是整行文本 —— 文本形状由
 * {@code base-util} 的 {@code LogsTest} 钉住，本类只管「什么时候发哪条、带哪些维度」。
 * 事件名一改，大板的聚合就静默失效，所以必须有断言盯着。
 */
public class LogSinkTickSinkTest {

    private static final long NOW = 1_700_000_000_000L;

    @Test
    public void healthyTickShouldEmitOnlyInfo() {
        RecordingSink sink = new RecordingSink();
        new LogSinkTickSink(sink).onTick(report(decision("2026-11-05", TickReport.Action.PUBLISHED, false)));

        assertEquals(1, sink.records.size());
        Record record = sink.records.get(0);
        assertEquals(LogLevel.INFO, record.level);
        assertEquals(LogSinkTickSink.EVENT_TICK, record.event);
        assertEquals(NOW, record.fields.get("nowMs"));
        assertEquals(1, record.fields.get("decisions"));
        assertEquals(true, record.fields.get("published"));
        assertEquals(0, record.fields.get("alerts"));
    }

    @Test
    public void overdueTickShouldAlsoEmitWarnWithPeriods() {
        RecordingSink sink = new RecordingSink();
        new LogSinkTickSink(sink).onTick(report(
                decision("2026-11-05", TickReport.Action.NO_RULE, true),
                decision("2026-11-06", TickReport.Action.FAILED, true)));

        assertEquals("无告警的 INFO 也要发（节拍曲线不能断）+ 一条 WARN", 2, sink.records.size());
        assertEquals(LogSinkTickSink.EVENT_TICK, sink.records.get(0).event);
        assertEquals(LogLevel.INFO, sink.records.get(0).level);
        assertEquals(2, sink.records.get(0).fields.get("alerts"));

        Record warn = sink.records.get(1);
        assertEquals(LogLevel.WARN, warn.level);
        assertEquals(LogSinkTickSink.EVENT_ALERTS, warn.event);
        assertEquals("告警事件要带上是哪几期，否则看板只知道「有告警」", "2026-11-05,2026-11-06",
                warn.fields.get("alertPeriods"));
    }

    @Test
    public void failureShouldBeErrorWithClassNameAndMessage() {
        RecordingSink sink = new RecordingSink();
        new LogSinkTickSink(sink).onFailure(NOW, new IllegalStateException("存储不可用"));

        assertEquals(1, sink.records.size());
        Record record = sink.records.get(0);
        assertEquals(LogLevel.ERROR, record.level);
        assertEquals(LogSinkTickSink.EVENT_FAILED, record.event);
        assertEquals("IllegalStateException", record.fields.get("error"));
        assertEquals("存储不可用", record.fields.get("message"));
    }

    @Test
    public void eventNamesShouldBeDashboardsFriendly() {
        // 小写点分：大板按 event 聚合，大小写/下划线混用会把一条曲线拆成几条
        assertTrue(LogSinkTickSink.EVENT_TICK.matches("[a-z][a-z0-9]*(\\.[a-z0-9]+)*"));
        assertTrue(LogSinkTickSink.EVENT_ALERTS.matches("[a-z][a-z0-9]*(\\.[a-z0-9]+)*"));
        assertTrue(LogSinkTickSink.EVENT_FAILED.matches("[a-z][a-z0-9]*(\\.[a-z0-9]+)*"));
    }

    // ------------------------------------------------------------------ 测试样例

    private static TickReport report(TickReport.PeriodDecision... decisions) {
        return new TickReport(NOW, List.of(decisions));
    }

    private static TickReport.PeriodDecision decision(String periodKey, TickReport.Action action, boolean overdue) {
        return new TickReport.PeriodDecision(periodKey, NOW, NOW + 1, action, action.name(), 0L, overdue);
    }

    /** 记录所有日志调用（断言事件名/级别/字段）。 */
    private static final class RecordingSink implements LogSink {

        private final List<Record> records = new ArrayList<>();

        @Override
        public void log(LogLevel level, String event, Map<String, Object> fields) {
            records.add(new Record(level, event, fields));
        }
    }

    private record Record(LogLevel level, String event, Map<String, Object> fields) {
    }
}
