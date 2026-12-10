package com.zyd.game.gameserver.config;

import com.zyd.game.gameserver.config.tables.ConfigSnapshotSource;
import com.zyd.game.gameserver.config.tables.ConfigSnapshotSources;
import com.zyd.game.gameserver.config.tables.ConfigTablesInitial;
import com.zyd.game.gameserver.config.tables.ConfigTablesRuntime;
import com.zyd.game.gameserver.log.DbAsynWriterManager;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.module.activity.config.ActivityConfigInitial;
import com.zyd.game.gameserver.module.item.ItemConfigTables;
import com.zyd.game.gameserver.redis.RedisProvider;
import com.zyd.game.gameserver.scheduler.SchedulerManager;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

public final class ConfigInitialManager implements ConfigInitial {
	public static final ConfigInitialManager INSTANCE = new ConfigInitialManager();

	private final List<ConfigInitial> configInitialList = new ArrayList<>();
	/** 互斥 {@link #initial()} 与 {@link #destory()}，保护启动/回滚进度下标 {@code index}。 */
	private final ReentrantLock lifecycleLock = new ReentrantLock();
	private int index = 0;

	public ConfigInitialManager() {
		// 以下有序
		configInitialList.add(MSWorkspaceConfigInitial.instance);
		// 文件型内容表配置：不依赖库 / Redis / 调度器，放在连库之前 —— 配错了尽早失败，
		// 不必先等一次可能超时的连库。不配 com.zyd.game.configDir 时它是空操作。
		// 「装哪些表」由各领域 provider 声明：这里是组合根，所以由它决定本进程装物品模块的表。
		// 同一个实例登记到 ConfigTablesRuntime，管理命令 reload_tables 通过它热更换快照。
		ConfigSnapshotSource snapshotSource = ConfigSnapshotSources.forProcess();
		ConfigTablesInitial tablesInitial = new ConfigTablesInitial(
				List.of(ItemConfigTables.INSTANCE), snapshotSource);
		ConfigTablesRuntime.install(tablesInitial, snapshotSource);
		configInitialList.add(tablesInitial);
		configInitialList.add(new DbConfigInitial());
		configInitialList.add(RedisProvider.instance);
		configInitialList.add(SchedulerManager.INSTANCE);
        configInitialList.add(new ConfigCacheInitial());
		// 活动配置（玩法配置版本 + 运营参数）：与真配置分两步 —— 启用与否互不影响，
		// 且它连的是 platform_config（各自的 properties），不依赖资源库。
		configInitialList.add(new ActivityConfigInitial());
		configInitialList.add(DbAsynWriterManager.instance);
        // 远程注册/心跳那一层已于 2026-11-16 随外部引擎路径删除，这里不再有它的初始化项。
        // 跨进程调用的替代品是 server-rpc（gRPC），它自己管连接与生命周期，不在这里初始化。
	}

	@Override
	public void initial() {
		lifecycleLock.lock();
		try {
			for (; index < configInitialList.size(); index++) {
				// 有异常，中断所有
				ConfigInitial configInitial = configInitialList.get(index);
				MainLogger.defaultLog.info("<ConfigInitialManager> init {}", configInitial.getClass().getName());
				configInitial.initial();
			}
		} finally {
			lifecycleLock.unlock();
		}
	}

	@Override
	public void destory() {
		lifecycleLock.lock();
		try {
			for (int i = index - 1; i >= 0; i--) {
				try {
					ConfigInitial configInitial = configInitialList.get(i);
					MainLogger.defaultLog.info("<ConfigInitialManager> destory {}", configInitial.getClass().getName());
					configInitial.destory();
				} catch (Throwable t) {
					MainLogger.defaultLog.error("<ConfigInitialManager> destroy error!", t);
				}
			}
			// 装载器引用一起清掉：关闭后管理命令不应该还能触发一次热更。
			ConfigTablesRuntime.uninstall();
		} finally {
			lifecycleLock.unlock();
		}
	}

}
