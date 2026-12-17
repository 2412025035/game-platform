package com.zyd.game.gameserver.risk;

import java.util.concurrent.TimeUnit;

import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleType;
import com.zyd.game.gameserver.scheduler.SchedulerManager;

/**
 * <b>风控状态刷新任务</b>：把轮询兜底装配成一条调度任务，并为将来的订阅加速留出同一个出口。
 *
 * <h2>为什么轮询是必需的</h2>
 * 轮询定时全量对账，天然自愈，断线也不丢状态。Redis 发布订阅不持久化，
 * 断线期间的变更会丢，所以订阅（如果将来加）<b>只能加速，不能替代轮询</b>。
 *
 * <h2>订阅怎么接</h2>
 * 两种来源最终都只调 {@link RiskRuntime#apply}。将来加订阅时，
 * 订阅回调里拉一次快照并 apply 即可，本类与守卫都不用改。
 *
 * <h2>为什么用固定延迟</h2>
 * 刷新变慢（Redis 抖动）时不应该堆积，{@link ScheduleType#WithFixedDelay} 正好。
 */
public final class RiskRefreshJob {

    /** 默认轮询周期：15 秒足够覆盖低频运营动作，代价可忽略。 */
    public static final long DEFAULT_PERIOD_SECONDS = 15L;

    private RiskRefreshJob() {
    }

    /**
     * 生成调度任务（轮询兜底）。
     *
     * @param poller 轮询器（通常是 {@link RiskSnapshotPoller}）
     * @param periodSeconds 轮询周期（秒）
     */
    public static JobContext pollJob(Runnable poller, long periodSeconds) {
        long period = periodSeconds <= 0 ? DEFAULT_PERIOD_SECONDS : periodSeconds;
        return new JobContext(poller, ScheduleType.WithFixedDelay, period * 1000L, period * 1000L,
                TimeUnit.MILLISECONDS, "RiskSnapshotPoll");
    }

    /**
     * 注册到主调度器。
     *
     * @param poller 轮询器
     * @param periodSeconds 轮询周期（秒）
     */
    public static void register(Runnable poller, long periodSeconds) {
        SchedulerManager.Schedulor.register(pollJob(poller, periodSeconds));
    }
}
