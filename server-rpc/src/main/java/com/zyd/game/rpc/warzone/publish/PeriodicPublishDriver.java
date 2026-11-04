package com.zyd.game.rpc.warzone.publish;

import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import com.zyd.game.misc.warzone.publish.PeriodicPublisher;
import com.zyd.game.misc.warzone.publish.TickReport;

/**
 * <b>常驻发布角色的调度驱动</b>：按固定间隔调用 {@link PeriodicPublisher#tick(long)}。
 *
 * <p><b>它只做三件事</b>：按节拍调用、把结果交给 {@link TickSink}、暴露计数。业务判定全在
 * {@code PeriodicPublisher} 里（纯逻辑、{@code nowMs} 显式传入），所以这里没有一行规则。
 *
 * <p><b>为什么 executor 由外部给</b>：线程的生命周期属于部署（发布角色常驻多久、几核、是否守护线程）。
 * 驱动自己 {@code new} 一个线程池，调用方就没法在关服时按顺序停它；反过来驱动也<b>不会</b>关闭
 * 别人的 executor —— 只取消自己的调度。
 *
 * <p><b>为什么用 {@code scheduleWithFixedDelay} 而不是 {@code scheduleAtFixedRate}</b>：
 * 固定频率在一轮很慢时会积压（下一轮紧接着开跑），而 tick 之间本来就不需要严格对齐；
 * 固定延迟保证「上一轮结束后再等一个间隔」。周期粒度是天，晚几秒没有任何影响。
 *
 * <p><b>为什么必须自己吞掉异常</b>：{@code ScheduledExecutorService} 的任务一旦抛出异常，
 * <b>后续执行会被静默取消</b>（没有日志、没有异常，只是不再跑）。所以 {@link #runOnce()} 自己 catch，
 * 记 {@code failedTickCount} 并交给 {@link TickSink#onFailure} —— 一次失败不能变成「永久停摆」。
 *
 * <p><b>并发</b>：{@link #start()} 幂等（重复调用只有一次生效）；{@link #tickNow()} 与调度线程可能同时跑，
 * 两个 tick 并发是安全的（发布侧有乐观锁，重复 tick 也不会产生第二个版本），只是多花一次数据库往返。
 */
public final class PeriodicPublishDriver implements AutoCloseable {

    /**
     * 每轮 tick 之后的通知出口。<b>必填</b>：告警往哪打（日志 / 监控 / 告警平台）是部署决定，
     * 驱动不替调用方选，也不提供「什么都不做」的默认实现 —— 静默默认会让告警悄悄消失。
     *
     * <p>两个方法都在<b>调度线程</b>上调用，必须快速返回（不要在里面做网络调用）。
     */
    public interface TickSink {

        /** 一轮 tick 正常返回（{@code report} 里可能有 {@code alerts()}，由实现决定怎么处置）。 */
        void onTick(TickReport report);

        /** 一轮 tick 抛出异常（驱动已记录计数并继续调度）。 */
        void onFailure(long nowMs, RuntimeException error);
    }

    private final ScheduledExecutorService executor;
    private final PeriodicPublisher publisher;
    private final long intervalMs;
    private final LongSupplier clockMs;
    private final TickSink sink;

    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicLong tickCount = new AtomicLong();
    private final AtomicLong failedTickCount = new AtomicLong();
    private volatile ScheduledFuture<?> future;

    /**
     * @param executor   由组合根提供的调度线程池（驱动不关闭它）
     * @param publisher  周期发布逻辑
     * @param intervalMs 间隔；必须为正
     * @param clockMs    时钟（用例注入固定值；生产用 {@code System::currentTimeMillis}）
     * @param sink       结果出口（必填）
     */
    public PeriodicPublishDriver(ScheduledExecutorService executor, PeriodicPublisher publisher, long intervalMs,
                                 LongSupplier clockMs, TickSink sink) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.sink = Objects.requireNonNull(sink, "sink");
        if (intervalMs <= 0) {
            throw new IllegalArgumentException("intervalMs 必须为正：" + intervalMs);
        }
        this.intervalMs = intervalMs;
    }

    /**
     * 开始按间隔跑。<b>首次延迟为 0</b>：进程重启后立刻补一轮（错过准备截止的周期会被这一轮补上）。
     *
     * <p><b>前置条件</b>：调用前必须保证规则源与目录已可用 —— 首轮是同步语义上的「立即」，
     * 依赖没就绪时首轮会记 {@code FAILED}（不算灾难，下一轮会重试）。
     *
     * @return {@code true} = 本次真的启动了；{@code false} = 已经在跑（幂等）
     */
    public boolean start() {
        if (!started.compareAndSet(false, true)) {
            return false;
        }
        future = executor.scheduleWithFixedDelay(this::runOnce, 0L, intervalMs, TimeUnit.MILLISECONDS);
        return true;
    }

    /**
     * 手动触发一轮（与调度共用同一路径：同样计数、同样走 sink）。
     *
     * @return 本轮报告；本轮抛异常时返回 {@code null}（异常已交给 {@link TickSink#onFailure}）
     */
    public TickReport tickNow() {
        return runOnce();
    }

    private TickReport runOnce() {
        long now = clockMs.getAsLong();
        TickReport report;
        try {
            report = publisher.tick(now);
        } catch (RuntimeException e) {
            failedTickCount.incrementAndGet();
            // 不往外抛：scheduleWithFixedDelay 的任务抛异常会让后续执行被静默取消。
            sink.onFailure(now, e);
            return null;
        }
        tickCount.incrementAndGet();
        sink.onTick(report);
        return report;
    }

    /** 成功完成的轮数（不含失败）。 */
    public long tickCount() {
        return tickCount.get();
    }

    /** 抛异常的轮数；持续增长说明规则源/目录/存储有问题，但调度本身仍在跑。 */
    public long failedTickCount() {
        return failedTickCount.get();
    }

    /**
     * 停止调度。
     *
     * <p><b>只取消后续轮次</b>：正在跑的那一轮会自然结束（不中断它 —— 中断可能让事务回滚到一半，
     * 也可能留下半条日志）。要等它跑完，由组合根在关 executor 时 {@code awaitTermination}。
     */
    @Override
    public void close() {
        started.set(false);
        ScheduledFuture<?> current = future;
        if (current != null) {
            current.cancel(false);
            future = null;
        }
    }

    /** 供监控展示的当前配置（间隔）。 */
    public long intervalMs() {
        return intervalMs;
    }
}
