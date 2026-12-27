package com.zyd.game.gameserver.module.room;

import com.zyd.game.misc.room.core.Room;

import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleType;
import com.zyd.game.gameserver.scheduler.SchedulerManager;
import com.zyd.game.misc.room.core.TimerScheduler;

/**
 * <b>房间计时器</b>：把 {@link TimerScheduler} 接到主服的公共调度器上。
 *
 * <h2>为什么到期任务要投回房间 actor，而不是在调度线程上直接跑</h2>
 * {@link Room} 的到期回调会改房间状态（阶段、座位、下一局）；
 * 调度线程直接执行就与 actor 里的命令处理并发改同一份状态。所以任务体只做一件事：
 * 把原任务<b>投递</b>进房间 actor 的串行上下文。代数是否过期仍由
 * {@code Room#onTimerFired} 自己判断（见设计 §6）。
 *
 * <h2>为什么用 Once 而不是周期任务</h2>
 * 房间计时器是「本阶段截止时刻」语义，每次武装都是新的一次性任务；
 * 用周期任务会让「重新武装」变成「先取消再注册」，反而更复杂。
 *
 * <h2>为什么注册器是可注入的</h2>
 * 直接调 {@link SchedulerManager#Schedulor} 会让用例一构造本类就拉起真实调度器；
 * 注入 {@link Registrar} 后，用例可以用手动触发的实现断言「到期 → 投回房间」这条链，
 * 生产路径仍走 {@link #onServerScheduler(String, TimerDispatch)}。
 *
 * <p><b>并发</b>：{@link #scheduleOnce} 由房间 actor 串行调用；{@code Future#cancel} 线程安全。
 */
public final class RoomTimerScheduler implements TimerScheduler {

    /** 把到期任务投回房间上下文（生产实现是房间 actor；用例里可以是同步执行）。 */
    @FunctionalInterface
    public interface TimerDispatch {
        void dispatch(String roomId, Runnable task);
    }

    /** 注册一个一次性任务；返回的 Future 用于取消。 */
    @FunctionalInterface
    public interface Registrar {
        Future<?> register(Runnable task, long delayMillis);
    }

    private final String roomId;
    private final TimerDispatch dispatch;
    private final Registrar registrar;

    public RoomTimerScheduler(String roomId, TimerDispatch dispatch, Registrar registrar) {
        this.roomId = roomId;
        this.dispatch = dispatch;
        this.registrar = registrar;
    }

    /**
     * 接主服公共调度器的生产实现。
     *
     * @param roomId  房号
     * @param dispatch 到期任务投回房间 actor
     * @return 计时器端口
     */
    public static RoomTimerScheduler onServerScheduler(String roomId, TimerDispatch dispatch) {
        return new RoomTimerScheduler(roomId, dispatch, (task, delayMillis) ->
                SchedulerManager.Schedulor.register(new JobContext(
                        task, ScheduleType.Once, delayMillis, 0L, TimeUnit.MILLISECONDS)));
    }

    @Override
    public TimerHandle scheduleOnce(long delayMillis, Runnable task) {
        Future<?> future = registrar.register(
                () -> dispatch.dispatch(roomId, task), Math.max(0L, delayMillis));
        return () -> future.cancel(false);
    }
}
