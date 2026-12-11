package com.zyd.game.gameserver.config;

import com.zyd.game.gameserver.scheduler.SchedulerManager;

/**
 * 配置链的一步（顺序见 {@code ConfigInitialManager} 的构造器）：把 {@code CommonConfig} / {@code PackageStateConfig} 两张配置表装进缓存并开始周期刷新。
 *
 * <p><b>为什么这里只有三行</b>：连库、建缓存、适配调度器都在 {@link ConfigCaches} 与
 * {@link SchedulerReloadAdapter} 里，这一步只负责"在正确的时机调用它们"。
 * 时机由 {@link ConfigInitialManager} 的有序列表决定：必须在 {@code DbConfigInitial}（资源库可用）
 * 与 {@code SchedulerManager}（调度器已 start）之后。
 *
 * <p><b>刷新周期 30 秒</b>：与外部的实现一致（{@code startReloadScheduler(scheduler, 30)}）。
 * 改小会让配置生效更快，但代价是每 30/period 秒一组 SELECT；改大则"改了配置过很久才生效"。
 * 要即时生效直接敲 GM 命令 {@code reload_config}
 * （{@link com.zyd.game.gameserver.admin.AdminHandler_ReloadConfig}），它只重读这两张表；
 * **不要**靠缩短周期来换即时性。
 *
 * <p><b>失败可见性</b>：缓存自己只记计数（{@code rounds} / {@code failures} / {@code lastFailure}）；
 * 失败计数变化时由 {@link ConfigCaches} 的状态上报任务做两件事：打一条 WARN，
 * 并把增量推给指标出口（{@link ReloadFailureReporter} → {@code EngineCounterSink}）。
 * 于是 GM {@code print_info} 里既有 {@code configReload} 一行（轮数 / 失败数 / 最近失败类型），
 * 也有 {@code counters.ConfigReload|common|failures} 这种可被采集的读数 —— 日志与指标两条路都有。
 *
 * <p><b>销毁顺序</b>：{@link ConfigInitialManager} 逆序回收，本步早于 {@code DbConfigInitial}，
 * 所以停刷新时资源库还活着 —— 停止本身不读库，但这条顺序保证了"停刷新"不会与"库已销毁"重叠。
 */
class ConfigCacheInitial implements ConfigInitial {

	/** 刷新周期（秒）；与外部实现一致。 */
	private static final long RELOAD_PERIOD_SECONDS = 30L;

	ConfigCacheInitial() {
	}

	@Override
	public void initial() {
		ConfigCaches.initial(new SchedulerReloadAdapter(SchedulerManager.Schedulor), RELOAD_PERIOD_SECONDS);
	}

	@Override
	public void destory() {
		ConfigCaches.destroy();
	}

}