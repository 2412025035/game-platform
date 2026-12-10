package com.zyd.game.gameserver.config;

import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleManagement;
import com.zyd.game.gameserver.scheduler.ScheduleType;
import com.zyd.game.misc.config.ReloadScheduler;

import java.util.Objects;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 把外部的 {@link ScheduleManagement} 适配成 {@code misc} 的 {@link ReloadScheduler} 端口。
 *
 * <p><b>为什么适配在游戏服这一侧</b>：{@code misc} 不认识调度框架（见 {@code ReloadScheduler} 的说明），
 * 而"游戏服用哪个调度器"是游戏服的事。适配器放这里，{@code misc} 就能保持「不认识引擎与角色」。
 *
 * <p><b>为什么用 {@link ScheduleType#WithFixedDelay}</b>：与外部的实现一致
 * （{@code KeyValueCache.startReloadScheduler} 用的就是它）。库变慢时它天然不重叠，
 * 详见 {@link ReloadScheduler} 的说明。
 *
 * <p><b>为什么再包一层 try/catch</b>：{@link ReloadScheduler} 的契约要求"任务抛异常不能杀死后续周期"。
 * 缓存自己已经吞了异常，这里再兜一层是为了让这个适配器<b>独立于调用方</b>也满足契约 ——
 * 以后有人把别的任务挂到这个端口上，不会因为忘写 try/catch 就悄悄停掉周期。
 *
 * <p><b>{@code cancel(false)} 而不是 {@code cancel(true)}</b>：{@code true} 会中断正在执行的线程，
 * 而那时线程通常卡在 JDBC 上 —— 中断对 JDBC 无效（驱动不响应 InterruptedException），
 * 却可能把 {@code Future} 标成已取消、让"还在跑"这件事更难排查。
 * 停止刷新的正确语义是"不再提交下一次"，不是"掐断这一次"。
 *
 * <p><b>并发</b>：无可变状态，可共享。
 *
 * <p><b>为什么是公开类型</b>：活动模块的配置链步骤（{@code ActivityConfigInitial}）与本类不在同一个包，
 * 但同样需要一个「调度器 → {@link ReloadScheduler}」的适配器；它不认识任何具体业务，可以安全共享。
 */
public final class SchedulerReloadAdapter implements ReloadScheduler {

    private final ScheduleManagement scheduler;

    public SchedulerReloadAdapter(ScheduleManagement scheduler) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    }

    @Override
    public Handle scheduleWithFixedDelay(Runnable task, long periodSeconds) {
        Objects.requireNonNull(task, "task");
        if (periodSeconds <= 0) {
            throw new IllegalArgumentException("<SchedulerReloadAdapter> periodSeconds 必须 > 0，实际 " + periodSeconds);
        }
        Runnable guarded = new Runnable() {
            @Override
            public void run() {
                try {
                    task.run();
                } catch (Throwable t) {
                    MainLogger.defaultLog.error("<SchedulerReloadAdapter> 周期任务抛异常（后续周期继续）", t);
                }
            }
        };
        Future<?> future = scheduler.register(new JobContext(guarded, ScheduleType.WithFixedDelay,
                periodSeconds, periodSeconds, TimeUnit.SECONDS));
        return new FutureHandle(future);
    }

    /** 句柄：{@code cancel()} 幂等（{@link Future#cancel} 本身就是幂等的）。 */
    private static final class FutureHandle implements Handle {

        private final Future<?> future;

        FutureHandle(Future<?> future) {
            this.future = future;
        }

        @Override
        public void cancel() {
            future.cancel(false);
        }
    }
}
