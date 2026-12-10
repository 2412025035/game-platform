package com.zyd.game.gameserver.scheduler;

import com.zyd.game.base.util.Threads;
import com.zyd.game.gameserver.config.ConfigInitial;
import com.zyd.game.gameserver.log.MainLogger;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class SchedulerManager implements ConfigInitial {
    public static final ExecutorService EVENT_ES = Executors.newFixedThreadPool(1, Threads.namedFactory("<<EventBus common_asyn>>"));
    public static final ScheduleManagement Schedulor = SchedulerFactory.createMonitorScheduleManagement(MainLogger.defaultLog, 10, "<<MSCommonScheduler>>", "MSCommonScheduler");
    public static final ScheduleManagement ZONE_SCHEDULER = SchedulerFactory.createMonitorScheduleManagement(MainLogger.defaultLog, 2, "<<MSZoneScheduler>>", "MSZoneScheduler");
    public static final ScheduleManagement SHARDING_SCHEDULER = SchedulerFactory.createShardingMonitorScheduleManagement(MainLogger.defaultLog, 3, "<MSShardingScheduler-%d>", "MSShardingScheduler");
    public static final ScheduleManagement SEASON_SCHEDULER = SchedulerFactory.createMonitorScheduleManagement(MainLogger.defaultLog, 5, "<<MSSeasonScheduler>>", "MSSeasonScheduler");

    public static final SchedulerManager INSTANCE = new SchedulerManager();

    private SchedulerManager() {
    }

    @Override
    public void initial() {
        Schedulor.start();
        ZONE_SCHEDULER.start();
        SHARDING_SCHEDULER.start();
        SEASON_SCHEDULER.start();
    }

    @Override
    public void destory() {
        SEASON_SCHEDULER.shutdown();
        SHARDING_SCHEDULER.shutdown();
        ZONE_SCHEDULER.shutdown();
        Schedulor.shutdown();
        List<Runnable> shutdownNow = EVENT_ES.shutdownNow();
        for (Runnable runnable : shutdownNow) {
            runnable.run();
            MainLogger.defaultLog.error("<<SchedulerManager>> EVENT_ES run : " + runnable);
        }
    }

    public static Future<?> runJobOnce(Runnable runnable) {
        return Schedulor.register(new JobContext(runnable, ScheduleType.Once, 0L, 0L, TimeUnit.MILLISECONDS));
    }

    public static Future<?> runJobOnce(int shardingKey, Runnable runnable) {
        JobContext jobContext = new JobContext(new ShardingRunnable(shardingKey, runnable),
                ScheduleType.Once, 0L, 0L, TimeUnit.MILLISECONDS);
        return SHARDING_SCHEDULER.register(jobContext);
    }

}
