package com.zyd.game.gameserver.user.cache;

import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleType;
import com.zyd.game.gameserver.scheduler.SchedulerManager;
import com.zyd.game.gameserver.user.UserManager;

import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * <b>离线用户的周期清理</b>：每 5 分钟调一次 {@code UserManager.prune}，
 * 让过期/超容的离线对象走各自的销毁回调。
 *
 * <p><b>为什么不写入 {@code UserManager} 自己的构造里</b>：调度句柄要被关服流程取消。
 * 分开之后 {@code destroy()} 能明确地把 {@code Future} 取消，而不是靠线程池整体关闭；
 * 句柄存在本类，{@code UserModuleLifecycle} 只管调 {@code init}/{@code destroy}。
 *
 * <p><b>并发</b>：{@code init}/{@code destroy} 由模块生命周期串行调用，
 * {@code future} 不用 volatile —— 它们不在热路径上，也不从别的线程读。
 */
public class UserOfflineCacheCheckManager {
    public final static UserOfflineCacheCheckManager INSTANCE = new UserOfflineCacheCheckManager();

    private UserOfflineCacheCheckManager() {
    }

    private static Future<?> future;

    public void init() {
        if (future == null) {
            future = SchedulerManager.Schedulor.register(new JobContext(UserManager.instance::prune, ScheduleType.WithFixedDelay, 0, 5, TimeUnit.MINUTES, this));
        }
    }

    public void destroy() {
        if (future != null) {
            future.cancel(false);
            future = null;
        }
    }
}
