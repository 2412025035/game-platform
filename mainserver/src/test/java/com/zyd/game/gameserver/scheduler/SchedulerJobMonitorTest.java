package com.zyd.game.gameserver.scheduler;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * {@link SchedulerJobMonitor} 与 {@link SchedulerJobMonitorContext} 的口径（纯逻辑）。
 *
 * <h2>为什么值得单独测</h2>
 * 这两个类接手了外部实现里"给调度器记指标"的那部分。指标本身不影响业务，
 * 但<b>指标键与 jobType 格式</b>一旦变了，监控面板会静默变成空白（面板不报错，只显示"最近没有数据"），
 * 于是"某天开始调度变慢"这件事就再也看不出来了。
 *
 * <h2>四条钉住的口径</h2>
 * <ol>
 *   <li>指标键逐字一致：{@code SchedulerStatus} / {@code SubmitTaskNum} / {@code FinishedTaskNum} /
 *       {@code RunningTaskCostTimeNS} / {@code TaskAsyncDelayTimeNS}；</li>
 *   <li>键顺序：{@code SchedulerStatus | schedulerName | jobType | metric}；</li>
 *   <li><b>周期任务的异步延迟只记第一次</b>（之后的时间差混着等待，没有诊断价值）；</li>
 *   <li>上下文类型不匹配要<b>抛</b>（否则指标全 0 而没人知道）。</li>
 * </ol>
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link SchedulerJobMonitor#KEY_SCHEDULER_STATUS} 改成 {@code "SchedulerStatus2"} →
 * {@link #metricKeysAreFrozen()} 与 {@link #keyOrderIsFrozen()} 同时红。
 */
public class SchedulerJobMonitorTest {

    /** 记录计数调用的出口：把键拼成一行，便于断言"键顺序 + 值"。 */
    private static final class RecordingSink implements SchedulerJobMonitor.CounterSink {

        private final List<String> events = new ArrayList<String>();

        @Override
        public void increaseCounter(long increment, Object... keys) {
            StringBuilder line = new StringBuilder();
            for (Object key : keys) {
                line.append(key).append('|');
            }
            line.append('=').append(increment);
            events.add(line.toString());
        }
    }

    private static JobContext jobContext(ScheduleType type, long delay, long period) {
        return new JobContext(new Runnable() {
            @Override
            public void run() {
            }
        }, type, delay, period, TimeUnit.SECONDS);
    }

    private static SchedulerJobMonitor monitor(RecordingSink sink) {
        return new SchedulerJobMonitor("testScheduler", sink);
    }

    @Test
    public void metricKeysAreFrozen() {
        assertEquals("SchedulerStatus", SchedulerJobMonitor.KEY_SCHEDULER_STATUS);
        assertEquals("SubmitTaskNum", SchedulerJobMonitor.Metric.SUBMIT_TASK_NUM.key());
        assertEquals("FinishedTaskNum", SchedulerJobMonitor.Metric.FINISHED_TASK_NUM.key());
        assertEquals("RunningTaskCostTimeNS", SchedulerJobMonitor.Metric.RUNNING_TASK_COST_TIME_NS.key());
        assertEquals("TaskAsyncDelayTimeNS", SchedulerJobMonitor.Metric.TASK_ASYNC_DELAY_TIME_NS.key());
    }

    @Test
    public void keyOrderIsFrozen() {
        RecordingSink sink = new RecordingSink();
        SchedulerJobMonitor monitor = monitor(sink);
        SchedulerJobMonitorContext context = new SchedulerJobMonitorContext(
                jobContext(ScheduleType.Once, 0L, 0L));

        monitor.afterJobRegister(context);

        assertEquals(1, sink.events.size());
        assertTrue("键顺序必须是 SchedulerStatus|schedulerName|jobType|metric，实际=" + sink.events.get(0),
                sink.events.get(0).startsWith("SchedulerStatus|testScheduler|"));
        assertTrue("最后一个键是指标类型", sink.events.get(0).contains("|SubmitTaskNum|="));
    }

    @Test
    public void jobTypeFormatIsFrozen() {
        SchedulerJobMonitorContext monitorContext = new SchedulerJobMonitorContext(
                jobContext(ScheduleType.WithFixedDelay, 0L, 30L));
        String jobType = monitorContext.getJobType();
        assertTrue("格式：类名-调度类型-delay-period-单位，实际=" + jobType,
                jobType.endsWith("-WithFixedDelay-0-30-SECONDS"));
    }

    @Test
    public void stringJobTypeIsUsedAsIs() {
        JobContext context = new JobContext(new Runnable() {
            @Override
            public void run() {
            }
        }, ScheduleType.Once, 0L, 0L, TimeUnit.MILLISECONDS, "my-explicit-job");
        assertEquals("显式 jobType 原样使用", "my-explicit-job",
                new SchedulerJobMonitorContext(context).getJobType());
    }

    @Test
    public void registerAndRunReportSubmitFinishAndCost() {
        RecordingSink sink = new RecordingSink();
        SchedulerJobMonitor monitor = monitor(sink);
        SchedulerJobMonitorContext context = new SchedulerJobMonitorContext(
                jobContext(ScheduleType.Once, 0L, 0L));

        monitor.afterJobRegister(context);
        context.setRegisterFinish();
        monitor.beforeJobRun(context);
        monitor.afterJobRun(context);

        assertEquals("注册记一次提交", 1, countOf(sink.events, "SubmitTaskNum"));
        assertEquals("执行完记一次完成", 1, countOf(sink.events, "FinishedTaskNum"));
        assertEquals("执行完记一次耗时", 1, countOf(sink.events, "RunningTaskCostTimeNS"));
        assertEquals("一次性任务每次执行都记异步延迟", 1, countOf(sink.events, "TaskAsyncDelayTimeNS"));
    }

    @Test
    public void periodicTaskReportsAsyncDelayOnlyOnFirstRun() {
        RecordingSink sink = new RecordingSink();
        SchedulerJobMonitor monitor = monitor(sink);
        SchedulerJobMonitorContext context = new SchedulerJobMonitorContext(
                jobContext(ScheduleType.WithFixedDelay, 0L, 30L));

        monitor.afterJobRegister(context);
        context.setRegisterFinish();
        monitor.beforeJobRun(context);
        monitor.afterJobRun(context);
        monitor.beforeJobRun(context);
        monitor.afterJobRun(context);
        monitor.beforeJobRun(context);
        monitor.afterJobRun(context);

        assertEquals("周期任务只在第一次记异步延迟", 1, countOf(sink.events, "TaskAsyncDelayTimeNS"));
        assertEquals("但每次执行都要记完成", 3, countOf(sink.events, "FinishedTaskNum"));
        assertEquals("每次执行都要记耗时", 3, countOf(sink.events, "RunningTaskCostTimeNS"));
        assertEquals("只注册一次", 1, countOf(sink.events, "SubmitTaskNum"));
    }

    @Test
    public void wrongContextTypeFailsLoudly() {
        SchedulerJobMonitor monitor = monitor(new RecordingSink());
        try {
            monitor.beforeJobRun(new ScheduleMonitorContext("someone-else"));
            fail("上下文类型不匹配必须抛 —— 静默跳过会让指标全 0 而没人知道");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("SchedulerJobMonitorContext"));
        }
    }

    @Test
    public void factoryAlwaysBuildsOurContext() {
        ScheduleMonitorContext context = new SchedulerMonitorContextFactory()
                .create(jobContext(ScheduleType.Once, 100L, 0L));
        assertTrue(context instanceof SchedulerJobMonitorContext);
    }

    /**
     * 计划开始时刻未设置时<b>不记</b>异步延迟（2026-11-23）。
     *
     * <p>不判这一条的话，`nanoTime - 0` 在 Windows 上等于「机器开机时长」——
     * 实测在探针里记出 `933593692608700ns ≈ 10.8 天`，面板上它只是一个「很大的数」，
     * 没人能看出那是「没测到」。
     */
    @Test
    public void asyncDelayIsNotReportedWhenPlannedStartIsUnset() {
        RecordingSink sink = new RecordingSink();
        SchedulerJobMonitor monitor = monitor(sink);
        SchedulerJobMonitorContext context = new SchedulerJobMonitorContext(
                jobContext(ScheduleType.Once, 0L, 0L));

        monitor.beforeJobRun(context);

        assertEquals("没有计划开始时刻就不该报延迟（否则报的是开机时长）", 0,
                countOf(sink.events, "TaskAsyncDelayTimeNS"));
    }

    /** 设好计划开始时刻后，延迟必须是「现在 - 计划开始」这一量级（纳秒级的小数）。 */
    @Test
    public void asyncDelayIsMeasuredFromPlannedStart() {
        RecordingSink sink = new RecordingSink();
        SchedulerJobMonitor monitor = monitor(sink);
        SchedulerJobMonitorContext context = new SchedulerJobMonitorContext(
                jobContext(ScheduleType.Once, 0L, 0L));
        context.setRegisterFinish();

        monitor.beforeJobRun(context);

        assertEquals(1, countOf(sink.events, "TaskAsyncDelayTimeNS"));
        long delay = valueOf(sink.events, "TaskAsyncDelayTimeNS");
        assertTrue("延迟应是「现在 - 计划开始」的微秒级量级，实际=" + delay,
                delay >= 0 && delay < 1_000_000_000L);
    }

    /**
     * <b>注册顺序</b>：计划开始时刻必须在交给裸调度器<b>之前</b>标记。
     *
     * <p>触发条件：{@code delay=0} 的周期任务在 {@code delegate.register} 内部就被调度线程执行
     * （{@code ScheduledThreadPoolExecutor} 允许这种立即执行）。若标记在 register 之后，
     * 第一次执行读到 0，记出的异步延迟是机器开机时长。
     *
     * <p>用「register 内同步执行任务」的假调度器把这个时序固定：标记在前 → 记到 1 次延迟；
     * 标记在后 → 0 次（被上一条的守卫跳过），用例红。
     */
    @Test
    public void plannedStartIsMarkedBeforeHandingToScheduler() {
        RecordingSink sink = new RecordingSink();
        SchedulerJobMonitor monitor = monitor(sink);
        MonitoredScheduleManagement scheduler = new MonitoredScheduleManagement(
                new ImmediateScheduleManagement(), monitor, new SchedulerMonitorContextFactory(), null);

        scheduler.register(jobContext(ScheduleType.WithFixedDelay, 0L, 30L));

        assertEquals("计划开始时刻必须在 register 之前标记（否则第一次执行记的是开机时长）",
                1, countOf(sink.events, "TaskAsyncDelayTimeNS"));
        assertEquals("注册仍要记一次提交", 1, countOf(sink.events, "SubmitTaskNum"));
    }

    @Test
    public void monitorHookFailureDoesNotFailBusinessJob() {
        RecordingSink sink = new RecordingSink();
        ScheduleMonitor failingMonitor = new ScheduleMonitor() {
            @Override
            public void beforeJobRegister(ScheduleMonitorContext context) {
                throw new IllegalStateException("monitor down");
            }

            @Override
            public void afterJobRegister(ScheduleMonitorContext context) {
                throw new IllegalStateException("monitor down");
            }

            @Override
            public void beforeJobRun(ScheduleMonitorContext context) {
                throw new IllegalStateException("monitor down");
            }

            @Override
            public void afterJobRun(ScheduleMonitorContext context) {
                throw new IllegalStateException("monitor down");
            }
        };
        java.util.concurrent.atomic.AtomicBoolean ran = new java.util.concurrent.atomic.AtomicBoolean();
        JobContext job = new JobContext(() -> ran.set(true), ScheduleType.Once, 0L, 0L, TimeUnit.SECONDS);
        MonitoredScheduleManagement scheduler = new MonitoredScheduleManagement(
                new ImmediateScheduleManagement(), failingMonitor, new SchedulerMonitorContextFactory(), null);

        scheduler.register(job);

        assertTrue("监控钩子抛异常不能阻止业务任务执行", ran.get());
        assertTrue("监控失败也不该污染正常路径的计数", sink.events.isEmpty());
    }

    private static int countOf(List<String> events, String metricKey) {
        int count = 0;
        for (String event : events) {
            if (event.contains("|" + metricKey + "|")) {
                count++;
            }
        }
        return count;
    }

    /** 取某指标第一次出现的值（事件格式 {@code ...|指标名|=值}）。 */
    private static long valueOf(List<String> events, String metricKey) {
        for (String event : events) {
            if (event.contains("|" + metricKey + "|")) {
                return Long.parseLong(event.substring(event.lastIndexOf('=') + 1));
            }
        }
        throw new AssertionError("没有找到指标 " + metricKey + " 的事件：" + events);
    }

    /** 「register 内就同步执行任务」的假调度器：把「任务可能先跑」这个时序放大到必然发生。 */
    private static final class ImmediateScheduleManagement implements ScheduleManagement {

        @Override
        public void start() {
        }

        @Override
        public void shutdown() {
        }

        @Override
        public void shutdownGracefully() {
        }

        @Override
        public java.util.concurrent.Future<?> register(JobContext jobContext) {
            jobContext.runnable.run();
            return null;
        }
    }
}