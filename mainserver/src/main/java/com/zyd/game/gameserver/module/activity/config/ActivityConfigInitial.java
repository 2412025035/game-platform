package com.zyd.game.gameserver.module.activity.config;

import com.zyd.game.gameserver.config.ConfigInitial;
import com.zyd.game.gameserver.config.SchedulerReloadAdapter;
import com.zyd.game.gameserver.scheduler.SchedulerManager;

/**
 * 配置链的一步（顺序见 {@code ConfigInitialManager} 的构造器）：把玩法配置版本与运营参数装进
 * 活动模块的缓存并开始周期刷新。
 *
 * <p><b>为什么与 {@code ConfigCacheInitial} 分开</b>：真·游戏服配置（{@code CommonConfig} /
 * {@code PackageStateConfig}）与玩法/活动配置是两件事，启用与否互不影响。拆成两步之后，
 * 「活动配置没配库」不会影响「真配置照常加载」，反之亦然。
 *
 * <p><b>时机</b>：只依赖 {@code SchedulerManager}（调度器已 start），排在 {@code ConfigCacheInitial}
 * 之后即可。它<b>不</b>依赖资源库 —— 活动配置连的是 {@code platform_config}，由各自的 properties 提供。
 *
 * <p><b>刷新周期 30 秒</b>：与真配置一致。改小会让配置生效更快，代价是更频繁的 SELECT；
 * 要即时生效直接敲 GM 命令 {@code reload_config}。
 */
public final class ActivityConfigInitial implements ConfigInitial {

    /** 刷新周期（秒）；与 {@code ConfigCacheInitial} 一致。 */
    private static final long RELOAD_PERIOD_SECONDS = 30L;

    public ActivityConfigInitial() {
    }

    @Override
    public void initial() {
        ActivityConfigCaches.initial(new SchedulerReloadAdapter(SchedulerManager.Schedulor), RELOAD_PERIOD_SECONDS);
    }

    @Override
    public void destory() {
        ActivityConfigCaches.destroy();
    }
}
