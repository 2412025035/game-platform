package com.zyd.game.crossserver.room;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.crossserver.CrossServerMetrics;
import com.zyd.game.misc.room.core.TimerScheduler;
import com.zyd.game.misc.room.runtime.RoomExecutor;

/** 分片持有调度器，调度线程只触发投递；房间在 Actor 内检查计时器代数。 */
final class CrossRoomTimers implements TimerScheduler.Factory, AutoCloseable {

    private final ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("room-timer").factory());
    private final RoomExecutor executor;
    private final LogSink log;

    CrossRoomTimers(RoomExecutor executor, LogSink log) {
        this.executor = executor;
        this.log = log;
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        scheduler.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
    }

    @Override
    public TimerScheduler create(String roomId) {
        return (delayMillis, task) -> {
            ScheduledFuture<?> future = scheduler.schedule(() -> {
                try {
                    executor.execute(roomId, () -> {
                        task.run();
                        return null;
                    }).whenComplete((ignored, error) -> {
                        if (error != null) {
                            failed(roomId, error);
                        }
                    });
                } catch (Throwable error) {
                    failed(roomId, error);
                }
            }, delayMillis, TimeUnit.MILLISECONDS);
            return () -> future.cancel(false);
        };
    }

    private void failed(String roomId, Throwable error) {
        log.log(LogLevel.WARN, CrossServerMetrics.EVENT_TIMER_FAILED,
                Logs.fields("roomId", roomId, "error", error.toString()));
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
