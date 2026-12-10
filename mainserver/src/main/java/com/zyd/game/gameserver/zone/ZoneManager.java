package com.zyd.game.gameserver.zone;

import com.zyd.game.gameserver.config.HeartbeatDb;
import com.zyd.game.gameserver.constant.DbAsynWriterNames;
import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.DbManager;
import com.zyd.game.gameserver.log.DateSqlSupplier;
import com.zyd.game.gameserver.log.DbAsynWriterManager;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.log.ShardingDbTableWriter;
import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleType;
import com.zyd.game.gameserver.scheduler.SchedulerManager;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserData;
import com.zyd.game.gameserver.user.UserService;
import com.zyd.game.gameserver.zone.config.ZoneConfig;
import com.zyd.game.gameserver.zone.config.ZoneConfigSource;
import com.zyd.game.gameserver.zone.config.ZoneLoader;
import com.zyd.game.gameserver.zone.config.ZoneMergeRecordDiff;
import com.zyd.game.gameserver.zone.config.ZoneRedirectIndex;
import com.zyd.game.gameserver.zone.config.ZoneResourceConfig;
import com.zyd.game.gameserver.zone.config.ZoneTopologySnapshot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * <b>区服管理者的门面</b>：对外暴露查询与生命周期，内部把"差异计算 / 创建 / 销毁 / 热更"交给
 * {@link ZoneRuntimeCoordinator}，自己只管三件事 —— 心跳上报、启动摘要、默认区服。
 *
 * <p><b>为什么不直接让业务用协调者</b>：协调者是包内实现（差异计算不该成为对外 API），
 * 而且心跳与摘要需要"当前有哪些活区服"这个运行期视角，正好由本类统一提供。
 */
public class ZoneManager {
	private final ZoneLoader zoneLoader;
	private final ZoneRuntimeCoordinator coordinator;
	private final DefaultZoneListener defaultZoneListener = new DefaultZoneListener();
	private Future<?> hearbeatFuture;

	/**
	 * 生产入口：配置来源与心跳共用同一个 {@link ZoneLoader}。
	 *
	 * <p>不再有 {@code static instance()}：管理者由 {@link ZoneService} 持有并决定何时创建。
	 * 这样「类加载即连库」的隐式时序消失 —— {@code ZoneLoader} 只在 {@code ZoneService.init()}
	 * 里创建，那时资源库与配置链已经就绪。
	 */
	public ZoneManager(ZoneLoader zoneLoader) {
		this(zoneLoader, zoneLoader, LocalZoneMatcher.byNodeId(NodeIdConfig.requireNodeId()));
	}

	/**
	 * 用例接缝：{@code configSource} 决定加载什么；{@code zoneLoader} 为 {@code null} 时不启心跳；
	 * {@code localZoneMatcher} 决定"哪些区服属于本机"（用例用 {@link LocalZoneMatcher#acceptAll()}
	 * 避免读部署配置）。
	 *
	 * <p>三个参数分开是为了让用例能喂假配置、不连库、不读 {@code msConfig.xml}。
	 */
	ZoneManager(ZoneConfigSource configSource, ZoneLoader zoneLoader, LocalZoneMatcher localZoneMatcher) {
		this.zoneLoader = zoneLoader;
		this.coordinator = new ZoneRuntimeCoordinator(MainLogger.defaultLog, configSource, localZoneMatcher);
		this.coordinator.addLifecycleListener(this.defaultZoneListener);
	}
	
	public boolean hasInited() {
		return this.coordinator.hasInited();
	}

	/**
	 * 注册生命周期监听器（就绪 / 销毁 / 合服记录变化），启动期调。
	 *
	 * <p>取代原先的五个注册口（{@code addZoneListener} / {@code addGlobalZoneListener} /
	 * {@code addZoneResourceListener} / {@code addGlobalZoneResourceListener} / {@code addZoneMergeListener}）：
	 * 那五个口子对应五套监听器接口，而真实订阅只有两处。
	 */
	public void addLifecycleListener(ZoneLifecycleListener listener) {
		this.coordinator.addLifecycleListener(listener);
	}

	public void init() {
		this.coordinator.init();
		logStartupSummary();
		this.coordinator.startReloadZoneScheduler(SchedulerManager.ZONE_SCHEDULER, 60);
		this.startHeartbeat();
	}

	/** 用例接缝：只做首次加载（不启热更调度、不启心跳）。 */
	void initGlobalOnly() {
		this.coordinator.init();
	}

	/**
	 * 用例接缝：造一个"全部区服都算本机、不连库、不启心跳/热更"的管理者，并完成首次加载。
	 *
	 * <p>给 {@code zone} 包之外的用例用（例如 {@code zone.config} 下要连测试库验证热更的那条）。
	 * 生产入口是 {@link #ZoneManager(ZoneLoader)}。
	 */
	public static ZoneManager forTest(ZoneConfigSource configSource) {
		ZoneManager manager = new ZoneManager(configSource, null, LocalZoneMatcher.acceptAll());
		manager.initGlobalOnly();
		return manager;
	}

	/**
	 * 打一条「区服到底加载到了什么」的摘要，并在<b>一个本地区服都没有</b>时给出诊断。
	 *
	 * <p>为什么成功路径也要打：原先这条路径一行日志都没有，于是「加载到 3 个」与「一个都没加载到」
	 * 在日志里的区别只是 {@code create zone} 那几行的有无；而空表、{@code IsUsing=0}、
	 * {@code ZoneResource.NodeId} 配错三种原因看起来完全一样，后两种只有登录时才暴露
	 * （回 {@code PARAM_ERROR(101)}，日志干净）。这段摘要让「本机 0 个 / 库里 N 个」在启动第一屏就可见。
	 *
	 * <p>为什么整段包 try/catch：摘要只是观测，不能因为它失败就让进程起不来
	 * （{@code getZoneConfig()} 等在极端状态下可能为 null）。失败也要可见 —— 否则
	 * 「没有摘要」会被读成「区服加载正常」。
	 */
	private void logStartupSummary() {
		try {
			int nodeId = NodeIdConfig.configured().orElse(0);
			List<ZoneConfig> allZoneConfigs = new ArrayList<>();
			for (Zone zone : this.coordinator.getZoneList()) {
				ZoneConfig zoneConfig = zone.getZoneConfig();
				if (zoneConfig != null) {
					allZoneConfigs.add(zoneConfig);
				}
			}
			List<Integer> localResourceIds = new ArrayList<>();
			for (ZoneResource unit : this.coordinator.getZoneResourceList()) {
				localResourceIds.add(unit.getZoneResourceId());
			}
			String diagnosis = ZoneStartupSummary.diagnosis(nodeId, allZoneConfigs);
			String message = ZoneStartupSummary.summary(nodeId, getZoneIdList(), localResourceIds,
					allZoneConfigs.size(), this.coordinator.getZoneResourceList().size(),
					heartbeatPeriodMS(), diagnosis);
			if (diagnosis == null) {
				MainLogger.defaultLog.info(message);
			} else {
				// 有诊断 = 本机没有任何区服。除了「开服前部署」这一种正常状态，其余都是配错了，
				// 所以统一按 WARN 打：宁可开服前多一条告警，也不要让配错静默到登录才发现。
				MainLogger.defaultLog.warn(message);
			}
		} catch (Throwable t) {
			MainLogger.defaultLog.warn("<ZoneManager> 区服加载摘要没有产出（不影响运行）", t);
		}
	}

	public void destroy() {
		this.stopHeartbeat();
		this.coordinator.stopReloadZoneScheduler();
		this.coordinator.destroy();
		this.heartBeat();// 再做一次，更新下人数
	}

	public Zone getZone(Integer zoneId) {
		return this.coordinator.getZone(zoneId);
	}

	public Zone getZone(String zoneName) {
		return this.coordinator.getZone(zoneName);
	}

	public List<Zone> getZoneList() {
		return this.coordinator.getZoneList();
	}
	
	public List<Zone> getZoneList(List<Integer> zoneIdList) {
		if (zoneIdList.isEmpty()) {
			return Collections.emptyList();
		}
		return this.coordinator.getZoneList(zoneIdList);
	}
	
	public List<Integer> getZoneIdList() {
		return this.coordinator.getZoneIdList();
	}

	/** 玩家资产库路由的唯一真源（随拓扑快照整份替换，见 {@code ZoneTopologySnapshot#userDbRouteTable()}）。 */
	public com.zyd.game.gameserver.zone.config.UserDbRouteTable getUserDbRouteTable() {
		return this.coordinator.snapshot().userDbRouteTable();
	}

	/**
	 * 当前拓扑快照（整份不可变，热更后换新对象）。
	 *
	 * <p><b>为什么要把快照本身暴露出来</b>：{@code zone.storage.ZoneDbRouter} 需要按 {@code unitId}
	 * 取单元库别名，而它不能依赖 {@code ZoneManager}（否则包依赖方向反过来）。
	 * 组合根只传一个 {@code Supplier} 给它，每次路由都取一次快照 —— 不要把它缓存成字段，
	 * 缓存等于热更后仍然路由到旧库（旧库在合服后会被删掉）。
	 */
	public ZoneTopologySnapshot getTopologySnapshot() {
		return this.coordinator.snapshot();
	}

	public ZoneResource getZoneResource(Integer zoneResourceId) {
		return this.coordinator.getZoneResource(zoneResourceId);
	}

	public List<ZoneResource> getZoneResourceList() {
		return this.coordinator.getZoneResourceList();
	}

	public List<Integer> getZoneResourceIdList() {
		return this.coordinator.getZoneResourceIdList();
	}

	/** 某个合服单元的配置视图（本机不承载时返回 {@code null}）。 */
	public ZoneResourceConfig getZoneResourceConfig(int zoneResourceId) {
		return this.coordinator.snapshot().unitById(zoneResourceId);
	}

	/** 手动加载一轮（探针 / 用例用；会阻塞等锁）。 */
	public void loadZoneList() {
		this.coordinator.loadZoneList();
	}

	/** 手动卸载全部（探针 / 用例用；会阻塞等锁）。 */
	public void unloadZoneList() {
		this.coordinator.unloadZoneList();
	}

	/** 合服重定向索引（老区号 → 目标单元）。 */
	public ZoneRedirectIndex getRedirectIndex() {
		return this.coordinator.snapshot().redirectIndex();
	}

	/** 某个区服的开服时间（含已被合掉的老区）；查不到返回 {@code null}。 */
	public Date getZoneOpenDateTime(int zoneId) {
		return this.coordinator.snapshot().openTimeOf(zoneId);
	}

	/** 某个区服的开服天数（含已被合掉的老区）；查不到返回 0。 */
	public int getZoneOpenDays(int zoneId, long nowMs) {
		return this.coordinator.snapshot().openDaysOf(zoneId, nowMs);
	}

	/** 已成功完成的加载轮数（首次加载算第 1 轮）。 */
	public long getLoadRoundCount() {
		return this.coordinator.getLoadRoundCount();
	}

	/** 上一轮加载算出的合服记录变化（诊断出口）。 */
	public ZoneMergeRecordDiff getLastMergeRecordDiff() {
		return this.coordinator.getLastMergeRecordDiff();
	}
	
	public Zone getDefaultZone() {
		return this.defaultZoneListener.defaultZone;
	}

	public void startHeartbeat() {
		if (hearbeatFuture != null || this.zoneLoader == null) {
			return;
		}
		int heartbeatPeriodMS = this.zoneLoader.getHeartbeatPeriodMS();
		this.hearbeatFuture = SchedulerManager.ZONE_SCHEDULER.register(new JobContext(new Runnable() {
			@Override
			public void run() {
				heartBeat();
			}
		}, ScheduleType.WithFixedDelay, 0, heartbeatPeriodMS, TimeUnit.MILLISECONDS));
	}

	/** 心跳周期；用例接缝下没有加载器时回落到默认值（不启心跳，只是摘要里要一个数）。 */
	private int heartbeatPeriodMS() {
		return this.zoneLoader == null
				? ZoneLoader.HEART_BEAT_PERIOD_SECONDS * 1000
				: this.zoneLoader.getHeartbeatPeriodMS();
	}

	private void heartBeat() {
		if (this.zoneLoader == null) {
			return;
		}
		try {
			List<Zone> zones = getZoneList();
			zoneLoader.keepHeartbeat(collectZoneImageInfos(zones));

			Map<Integer, Map<Integer, ZonePlatformState>> zoneId2PlatformId2State =
					collectPlatformUserCounts(zones);
			writeZonePlatformState(zoneId2PlatformId2State);
			writeZonePlatformOnlineLog(zoneId2PlatformId2State);
		} catch (Throwable t) {
			MainLogger.defaultLog.error("<ZoneManager> heart beat error!", t);
		}
	}

	/** 每个区服一条"我在哪、我在线多少人"（`ZoneState` 的主键是 `(ZoneId, ImageId)`）。 */
	private List<ZoneLoader.ZoneImageInfo> collectZoneImageInfos(List<Zone> zones) {
		String host = LocalEndpoint.host();
		int port = LocalEndpoint.port();
		List<ZoneLoader.ZoneImageInfo> result = new ArrayList<>(zones.size());
		for (Zone zone : zones) {
			result.add(new ZoneLoader.ZoneImageInfo(zone.getZoneId(), 1, host, port,
					zone.getOnlineUserCount(), zone.getZoneConfig().getMaxOnlineCount()));
		}
		return result;
	}

	/**
	 * 按"区服 → 渠道"统计在线人数。
	 *
	 * <p>用 {@link LinkedHashMap} 而不是 {@code HashMap}：写库顺序稳定，排查时同一份数据两次导出的
	 * 行序一致（{@code HashMap} 的顺序取决于 hash，diff 全是噪音）。
	 */
	private Map<Integer, Map<Integer, ZonePlatformState>> collectPlatformUserCounts(List<Zone> zones) {
		Map<Integer, Map<Integer, ZonePlatformState>> result = new LinkedHashMap<>(10, 0.75f, false);
		for (Zone zone : zones) {
			Map<Integer, ZonePlatformState> platformId2State = new LinkedHashMap<>(10, 0.75f, false);
			result.put(zone.getZoneId(), platformId2State);
			for (User user : zone.getOnlineUsers()) {
				UserData userData = UserService.instance.getUserDataMaybeNull(user);
				if (userData == null) {
					continue;
				}
				ZonePlatformState state = platformId2State.get(userData.getChannelId());
				if (state == null) {
					state = new ZonePlatformState(zone, userData.getChannelId());
					platformId2State.put(userData.getChannelId(), state);
				}
				state.userCount++;
			}
		}
		return result;
	}

	/** 更新 `ZonePlatformState` 表（每区服每渠道一行）。 */
	private void writeZonePlatformState(Map<Integer, Map<Integer, ZonePlatformState>> zoneId2PlatformId2State) {
		List<Object[]> params = new ArrayList<>();
		for (Map<Integer, ZonePlatformState> platformId2State : zoneId2PlatformId2State.values()) {
			for (ZonePlatformState state : platformId2State.values()) {
				params.add(new Object[] {state.zone.getZoneId(), state.platformId, state.userCount});
			}
		}
		if (params.isEmpty()) {
			return;
		}
		Db db = HeartbeatDb.get();
		db.executeCommand("REPLACE INTO `ZonePlatformState`(`ZoneId`,`PlatformId`,`RecordDateTime`,`UserCount`)VALUES(?,?,NOW(),?)",
				params);
	}

	/** 追加"区服 × 渠道 × 时间"的在线日志（按天分表，见 {@link PlatformOnlineLog}）。 */
	private void writeZonePlatformOnlineLog(Map<Integer, Map<Integer, ZonePlatformState>> zoneId2PlatformId2State) {
		Date recordDateTime = new Date();
		for (Map<Integer, ZonePlatformState> platformId2State : zoneId2PlatformId2State.values()) {
			for (ZonePlatformState state : platformId2State.values()) {
				PlatformOnlineLog.add(state.zone.getZoneResourceId(),
						state.zone.getZoneId(), state.platformId, recordDateTime, state.userCount);
			}
		}
	}

	public void stopHeartbeat() {
		if (hearbeatFuture == null) {
			return;
		}
		hearbeatFuture.cancel(true);
		hearbeatFuture = null;
	}

	private static class ZonePlatformState {
		public final Zone zone;
		public final int platformId;
		public int userCount;
		
		public ZonePlatformState(Zone zone, int platformId) {
			super();
			this.zone = zone;
			this.platformId = platformId;
			this.userCount = 0;
		}
	}

	/**
	 * <b>默认区服</b>：登录时没带区号（{@code zoneId <= 0}）就落到这里 —— 取"编号最小的活区服"。
	 *
	 * <p>为什么单独一个监听器而不是散在管理者里：它只关心"区服就绪 / 已销毁"两个时点，
	 * 而且必须<b>在区服摘出索引之后</b>才重选（{@code onZoneDestroyed} 的语义），
	 * 否则会把正在销毁的服重新选成默认区服。
	 */
	private final class DefaultZoneListener implements ZoneLifecycleListener {

		private volatile Zone defaultZone;

		@Override
		public void onZoneReady(Zone zone) {
			Zone current = this.defaultZone;
			if (current == null || current.getZoneId() > zone.getZoneId()) {
				setDefaultZone(zone);
			}
		}

		@Override
		public void onZoneDestroyed(Zone zone) {
			Zone current = this.defaultZone;
			if (current == null || current.getZoneId() != zone.getZoneId()) {
				return;
			}
			List<Zone> zoneList = ZoneManager.this.getZoneList();
			setDefaultZone(zoneList.isEmpty() ? null : zoneList.get(0));
		}

		private void setDefaultZone(Zone newZone) {
			Zone oldZone = this.defaultZone;
			this.defaultZone = newZone;
			MainLogger.defaultLog.info("<ZoneManager> set default zone. oldZone={} newZone={}", oldZone, newZone);
		}
	}

	/**
	 * <b>"区服 × 渠道 × 时间"的在线日志</b>（按天分表 {@code ZonePlatformOnlineLog<日期>}）。
	 *
	 * <p><b>为什么是嵌套类而不是独立文件</b>：它只有本类一个调用方，且持有一个静态的
	 * {@link ShardingDbTableWriter} —— 嵌套类的静态字段同样是<b>首次使用时</b>才初始化，
	 * 所以搬进本类不会让"注册异步写库"提前到管理者类加载那一刻。
	 */
	private static final class PlatformOnlineLog {

		private static final long PERIOD_MS = 20 * 1000L;// 每20秒触发回写
		private static final int SIZE_TRIGGER_FLUSH = 500;// 每500条触发回写
		private static final String EXECUTE_SQL = "INSERT INTO `${TableName}`(`ZoneId`,`PlatformId`,`RecordDateTime`,`UserCount`)VALUES(?,?,?,?)";
		private static final String CREATE_TABLE_SQL = "CREATE TABLE IF NOT EXISTS `${TableName}`(`ZoneId` int(10) unsigned NOT NULL,`PlatformId` int(10) unsigned NOT NULL,`RecordDateTime` datetime NOT NULL,`UserCount` int(10) unsigned NOT NULL,KEY `Index_ZoneIdAndPlatformId`(`ZoneId`,`PlatformId`)) ENGINE=InnoDB DEFAULT CHARSET=utf8";
		private static final ShardingDbTableWriter WRITER = DbAsynWriterManager.instance.addDbAsynWriter(
				new ShardingDbTableWriter(DbAsynWriterNames.ZONE_PLATFORM_ONLINE_LOG,
						PERIOD_MS, SIZE_TRIGGER_FLUSH, shardingObject -> {
							return DbManager.getInstance().getDbGroup("zonelog").getDb(shardingObject);
						},
						new DateSqlSupplier(EXECUTE_SQL, "TableName", "ZonePlatformOnlineLog%s"),
						new DateSqlSupplier(CREATE_TABLE_SQL, "TableName", "ZonePlatformOnlineLog%s")));

		private PlatformOnlineLog() {
		}

		static void add(int zoneResourceId, int zoneId, int platformId, Date recordDateTime, int onlineUserCount) {
			WRITER.addParams(zoneResourceId, recordDateTime, new Object[] {zoneId, platformId, recordDateTime, onlineUserCount});
		}
	}
}
