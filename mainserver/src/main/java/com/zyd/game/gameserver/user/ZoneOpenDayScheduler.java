package com.zyd.game.gameserver.user;

import com.zyd.game.gameserver.event.EventBus;
import com.zyd.game.gameserver.event.zone.ZoneOpenDaysChangeEvent;
import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleType;
import com.zyd.game.gameserver.scheduler.SchedulerManager;
import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.gameserver.zone.ZoneLifecycleListener;
import com.zyd.game.gameserver.zone.ZoneResource;
import com.zyd.game.gameserver.zone.ZoneService;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * <b>按合服单元巡检「开服天数是否变化」</b>：每个单元一个固定延迟任务，天数变化时向在线玩家投递
 * {@link ZoneOpenDaysChangeEvent}。
 *
 * <p><b>为什么任务句柄存在本类自己的表里</b>：早先它挂在 {@code ZoneResource} 的动态属性表上
 * （{@code buildPropIfAbsent(ZONE_OPEN_DAY, …)}）。那张表同时承担「业务随便挂点东西」与
 * 「框架管理定时任务」两件事，结果谁都不清楚某个键的生命周期由谁负责；而且单元销毁时
 * 必须恰好取回并 cancel 那个句柄，漏一步就是一条永远在跑的定时任务（它持有单元引用，
 * 单元也回收不掉）。现在句柄只存在这里，{@code onUnitReady} 建、{@code onUnitWillDestroy} 删，
 * 一一对应。
 *
 * <p><b>重复 ready 不会泄漏</b>：同一个单元若在本进程被 ready 两次（例如热更重建后再次就绪），
 * 旧任务会被 cancel 再替换 —— 否则每重建一次就多一条巡检。
 *
 * <p><b>并发</b>：{@link ConcurrentHashMap}，键是 {@code zoneResourceId}。回调发生在区服加载线程
 * （{@code onUnitReady} / {@code onUnitWillDestroy}）与关服线程（{@link #destroy()}）上，
 * 两处都可能操作同一个键；{@code put} 返回被替换的句柄后由调用方 cancel，{@code remove} 返回被摘下的句柄，
 * 因此不会出现「cancel 了别人的任务」或「漏 cancel」。
 */
public class ZoneOpenDayScheduler {
    public static final ZoneOpenDayScheduler INSTANCE = new ZoneOpenDayScheduler();

    /** 每个合服单元一条巡检任务。 */
    private final ConcurrentHashMap<Integer, Future<?>> jobsByUnitId = new ConcurrentHashMap<>();

    public void init(){
        ZoneService.instance.addLifecycleListener(new ZoneLifecycleListener() {
            @Override
            public void onUnitReady(ZoneResource unit) {
                startUnit(unit);
            }

            @Override
            public void onUnitWillDestroy(ZoneResource unit) {
                stopUnit(unit);
            }
        });
    }

    /** 启动（或重启）该单元的巡检任务；同一单元已有任务时先取消旧的。 */
    void startUnit(ZoneResource zoneResource) {
        Future<?> jobFuture = register(zoneResource);
        Future<?> previous = jobsByUnitId.put(zoneResource.getZoneResourceId(), jobFuture);
        if (previous != null) {
            previous.cancel(false);
        }
    }

    /** 停掉并移除该单元的巡检任务；没有任务时是空操作。 */
    void stopUnit(ZoneResource zoneResource) {
        Future<?> jobFuture = jobsByUnitId.remove(zoneResource.getZoneResourceId());
        if (jobFuture != null) {
            jobFuture.cancel(false);
        }
    }

    /**
     * 注册定时任务。
     *
     * <p>单独成一个方法是为了让用例覆写它 —— 否则用例一跑就会真的起一条 60 秒周期的调度线程，
     * 而用例要断言的只是「句柄有没有被建 / 被 cancel / 被移除」。
     */
    Future<?> register(ZoneResource zoneResource) {
        JobContext jobContext = new JobContext(new NotifyZoneOpenDaysChangeTask(zoneResource),
                ScheduleType.WithFixedDelay, 60, 3, TimeUnit.SECONDS);
        return SchedulerManager.Schedulor.register(jobContext);
    }

    /** 关服：取消全部巡检任务并清空句柄表（幂等）。 */
    public void destroy(){
        for (Future<?> jobFuture : jobsByUnitId.values()) {
            jobFuture.cancel(false);
        }
        jobsByUnitId.clear();
    }

    /** 当前挂着的巡检任务数（诊断/用例用）。 */
    int scheduledUnitCount() {
        return jobsByUnitId.size();
    }



    private static class NotifyZoneOpenDaysChangeTask implements Runnable {
        private final ZoneResource zoneResource;
        private final Zone minOpenZone;
        private long nodeWhenZoneOpenDayChange;

        NotifyZoneOpenDaysChangeTask(ZoneResource zoneResource){
            this.zoneResource = zoneResource;
            minOpenZone = zoneResource.getMinOpenZone();
            nodeWhenZoneOpenDayChange = System.currentTimeMillis();
        }

        @Override
        public void run() {
            long curTime = System.currentTimeMillis();
            int preZoneOpenDays = ZoneService.instance.getZoneOpenDays(minOpenZone,nodeWhenZoneOpenDayChange);
            int curZoneOpenDays = ZoneService.instance.getZoneOpenDays(minOpenZone,curTime);
            if(preZoneOpenDays != curZoneOpenDays){
                nodeWhenZoneOpenDayChange = curTime;
                notifyZoneOpenDayChange(curZoneOpenDays);
            }
        }

        private void notifyZoneOpenDayChange(int zoneOpenDays) {
            zoneResource.getOnlineUsers().forEach(user ->
                    UserService.instance.runIfOnline(user.getId(), zoneResource.getOnlineUserGetter(),
                            user1 -> EventBus.COMMON_SYN.post(new ZoneOpenDaysChangeEvent(user1,zoneOpenDays))));
        }
    }
}
