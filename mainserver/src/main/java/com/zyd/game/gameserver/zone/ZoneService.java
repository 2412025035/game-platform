package com.zyd.game.gameserver.zone;

import com.zyd.game.gameserver.config.HeartbeatDb;
import com.zyd.game.gameserver.db.DbNames;
import com.zyd.game.gameserver.db.runtime.DbManager;
import com.zyd.game.actor.ActorRuntimeMonitor;
import com.zyd.game.actor.ActorScope;
import com.zyd.game.actor.ActorShutdownDisposition;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.zone.config.ZoneConfig;
import com.zyd.game.gameserver.zone.config.ZoneLoader;
import com.zyd.game.gameserver.zone.config.ZoneUnitConfig;
import com.zyd.game.gameserver.zone.placement.ZoneScopeHandle;
import com.zyd.game.gameserver.zone.config.ZoneTopologySnapshot;

import javax.annotation.Nullable;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>区服/合服单元的唯一门面</b>：业务侧（登录、统计、GM、跨服路由）只认这一个入口。
 *
 * <p><b>为什么合并成一个门面</b>：原先有 {@code ZoneService}（本地运行期对象）与
 * {@code GlobalZoneService}（全局视图）两套入口，两边各有一份"直接版 / 静默版"语义，
 * 调用方必须先判断"我该用哪个门面"，而判断错了的表现是"查不到服"——它和"这个服不存在"
 * 完全一样，不会报错。现在本地对象与全局视图都从这里出，管理者 {@link ZoneManager}
 * 不再有静态单例，由本类持有并决定生命周期。
 *
 * <p><b>两套语义仍然保留</b>（它们回答的是两个不同问题）：
 * <ul>
 *   <li><b>直接版</b>（{@link #getZone} / {@link #getZoneList} …）：管理者没起来就<b>抛</b>。
 *       启动期之后的代码应该用这些 —— 那时没起来就是真缺陷，静默返回空会让"一个服都没有"
 *       看起来像正常状态；</li>
 *   <li><b>Silently 版</b>（{@link #getZoneSilently} / {@link #getZoneUnitListSilently} …）：
 *       管理者没起来就返回 {@code null} / 空列表。给"可能早于区服加载"的路径用
 *       （手工探针、关服过程中的清理）。</li>
 * </ul>
 *
 * <p><b>并发</b>：{@link #init()} / {@link #destroy()} 用 {@link ReentrantLock} 串行化（模块约定禁用
 * {@code synchronized}）；查询读 {@code volatile} 的 {@link #manager}，不加锁。
 */
public class ZoneService {
	public static final ZoneService instance = new ZoneService();

	private final ReentrantLock lifecycleLock = new ReentrantLock();

	private volatile ZoneManager manager;

	private ZoneService() {
	}

	/**
	 * 初始化：没有管理者就按生产口径建一个（{@code ZoneLoader} 在这里才创建，那时资源库与配置链已就绪），
	 * 然后加载。重复调用不会重建管理者（首次创建后复用）。
	 */
	public void init() {
		lifecycleLock.lock();
		try {
			if (this.manager == null) {
				ZoneLoader loader = new ZoneLoader(
						DbManager.getInstance().getDb(DbNames.RESOURCE), HeartbeatDb.get());
				this.manager = new ZoneManager(loader);
			}
			this.manager.init();
		} finally {
			lifecycleLock.unlock();
		}
	}

	/**
	 * 用例接缝：装一个已构造的管理者，<b>只</b>初始化全局部分（不启热更调度、不启心跳）。
	 *
	 * <p>生产走 {@link #init()}；这里把"造加载器（要 {@code Db}）"与"加载配置"分开，用例才能喂假配置。
	 */
	void installManagerForTest(ZoneManager manager) {
		lifecycleLock.lock();
		try {
			this.manager = manager;
			manager.initGlobalOnly();
		} finally {
			lifecycleLock.unlock();
		}
	}

	/** 销毁并清掉管理者；<b>幂等</b>。 */
	public void destroy() {
		lifecycleLock.lock();
		try {
			ZoneManager manager = this.manager;
			if (manager != null) {
				manager.destroy();
				this.manager = null;
			}
		} finally {
			lifecycleLock.unlock();
		}
	}

	public boolean hasInited() {
		ZoneManager manager = this.manager;
		return manager != null && manager.hasInited();
	}

	// ========== 监听器注册 ==========

	/**
	 * 注册生命周期监听器（就绪 / 销毁 / 合服记录变化），启动期调。
	 *
	 * <p>合服记录变化也在同一个接口里（{@code onMergeRecordsChanged}）：活动模块用它决定
	 * 「忽略 / 新开实例 / 延长」。只在<b>合服记录真的变化</b>时回调，首次加载不回调；
	 * 回调在加载线程上，监听器应快速返回。
	 */
	public void addLifecycleListener(ZoneLifecycleListener listener) {
		requireManager().addLifecycleListener(listener);
	}

	// ========== 本地运行期对象（直接版：没起来就抛） ==========

	public Zone getZone(Integer zoneId) {
		return requireManager().getZone(zoneId);
	}

	public Zone getZone(String zoneName) {
		return requireManager().getZone(zoneName);
	}

	public List<Zone> getZoneList() {
		return requireManager().getZoneList();
	}

	public List<Integer> getZoneIdList() {
		return requireManager().getZoneIdList();
	}

	/**
	 * 玩家资产库路由的<b>唯一真源</b>（原始区号 → {@code user_z<originZoneId>}，含已合服老区）。
	 *
	 * <p><b>为什么从服务这里暴露</b>：物品 / 流水 / 命令记录 / 邮件四条仓储都要按它路由，
	 * 而它们拿不到 {@code ZoneManager}。{@code ItemStoreExtension} 与 {@code MailboxExtension}
	 * 把它作为 {@code Supplier} 传给各仓储的配置，热更后自动看到新表（不要把它缓存成字段）。
	 */
	public com.zyd.game.gameserver.zone.config.UserDbRouteTable getUserDbRouteTable() {
		return requireManager().getUserDbRouteTable();
	}

	/**
	 * 当前拓扑快照（整份不可变，热更后换新对象）。
	 *
	 * <p><b>为什么服务层要暴露它</b>：{@code zone.storage.ZoneDbRouter} 按 {@code unitId} 解析
	 * {@code zone_u<unitId>} 库别名，需要「当前快照」而不是某个时刻的快照。组合根把
	 * {@code zoneService::getTopologySnapshot} 作为 {@code Supplier} 传进去即可（每次路由都取最新）。
	 *
	 * @throws IllegalStateException 引擎还没就绪
	 */
	public ZoneTopologySnapshot getTopologySnapshot() {
		return requireManager().getTopologySnapshot();
	}

	/**
	 * 立即重载一轮区服（归属变化时由排空协调器触发）。
	 *
	 * <p><b>为什么需要它</b>：热更默认 60 秒一轮；切主时新主要尽快加载、旧主要尽快卸载，
	 * 等 60 秒会让「归属已切、流量还在旧主」的窗口过长。协调器只在归属集合变化时调一次，
	 * 不会把热更变成高频轮询。
	 *
	 * <p><b>会阻塞</b>：它同步读资源库并创建/销毁运行期对象；调用方应在自己的调度线程上调用，
	 * 不要放在登录/写路径里。
	 *
	 * @throws IllegalStateException 引擎还没就绪
	 */
	public void reloadZonesNow() {
		requireManager().loadZoneList();
	}

	public Zone getDefaultZone() {
		return requireManager().getDefaultZone();
	}

	public List<ZoneUnit> getZoneUnitList() {
		return requireManager().getZoneUnitList();
	}

	public ZoneUnit getZoneUnit(int zoneUnitId) {
		return requireManager().getZoneUnit(zoneUnitId);
	}

	// ========== 本地运行期对象（Silently 版：没起来就返回 null / 空） ==========

	public Zone getZoneSilently(Integer zoneId) {
		ZoneManager manager = readyManagerOrNull();
		return manager == null ? null : manager.getZone(zoneId);
	}

	public List<ZoneUnit> getZoneUnitListSilently() {
		ZoneManager manager = readyManagerOrNull();
		return manager == null ? Collections.<ZoneUnit>emptyList() : manager.getZoneUnitList();
	}

	public ZoneUnit getZoneUnitSilently(int zoneUnitId) {
		ZoneManager manager = readyManagerOrNull();
		return manager == null ? null : manager.getZoneUnit(zoneUnitId);
	}

	/**
	 * 交接：关闭该合服单元的本地资源，并按归属域关闭它名下全部 actor。
	 * <p>
	 * 由排空协调器在刷库（FLUSHED）之后调用 —— <b>顺序不能反</b>：先关 actor 再刷库会拿不到内存状态，
	 * 等于丢数据。重复调用安全（{@link ZoneUnit#close()} 是 CAS，{@code closeScope} 对空域返回 0）。
	 * <p>
	 * {@code closeScope} 是异步的：本方法不阻塞排空 tick 线程，失败只记 WARN（已摘除的数量会写进日志）。
	 */
	public void handoverUnit(int unitId) {
		ZoneUnit unit = getZoneUnitSilently(unitId);
		if (unit != null) {
			new ZoneScopeHandle(unitId, unit).close();
		}
		ActorRuntimeMonitor.closeScope(
						new ActorScope("unit", unitId),
						ActorShutdownDisposition.MUST_CONSUME,
						ACTOR_SCOPE_CLOSE_TIMEOUT_MS)
				.whenComplete((removed, error) -> {
					if (error != null) {
						MainLogger.defaultLog.warn(
								"<ZoneService> closeScope failed, unitId={}, error={}", unitId, error.toString());
					} else {
						MainLogger.defaultLog.info(
								"<ZoneService> unit handed over, unitId={}, actorsRemoved={}", unitId, removed);
					}
				});
	}

	/** closeScope 的等待上限（毫秒）。与关服时的 graceful 超时同量级。 */
	private static final long ACTOR_SCOPE_CLOSE_TIMEOUT_MS = 15_000L;

	// ========== 合服单元（配置视图） ==========

	/**
	 * 某个合服单元的配置视图；本机不承载该单元时返回 {@code null}。
	 *
	 * <p>返回的是<b>配置</b>（库名、用户库列表、userId 区间、Redis 节点名、合服记录），
	 * 不是运行期对象 —— 用它的人（GM 批量、离线批处理）只需要"该单元的用户库有哪些"。
	 */
	public ZoneUnitConfig getZoneUnitConfig(int zoneUnitId) {
		return requireManager().getZoneUnitConfig(zoneUnitId);
	}

	public List<Integer> getZoneUnitIdList() {
		return requireManager().getZoneUnitIdList();
	}

	// ========== 便捷查询 ==========

	/** 按 zoneId 取合服单元 id；查不到返回默认值并打 WARN（日志里带 zoneId 与默认值）。 */
	public int getZoneUnitIdByZoneId(Integer zoneId, int defaultValue) {
		Zone zone = requireManager().getZone(zoneId);
		if (zone == null) {
			logMissingZone(zoneId, defaultValue);
			return defaultValue;
		}
		return zone.getZoneUnitId();
	}

	/** 按 zoneId 取对外展示编号；查不到返回默认值并打 WARN。 */
	public int getZoneDisplayIdByZoneId(Integer zoneId, int defaultValue) {
		Zone zone = requireManager().getZone(zoneId);
		if (zone == null) {
			logMissingZone(zoneId, defaultValue);
			return defaultValue;
		}
		return zone.getZoneDisplayId();
	}

	/** 按 userId 反查合服单元 id；查不到返回默认值并打 WARN。 */
	public int getZoneUnitIdByUserId(Long userId, int defaultValue) {
		OptionalInt zoneUnitId = requireManager().getTopologySnapshot().unitIdOfUser(userId.longValue());
		if (zoneUnitId.isEmpty()) {
			logMissingResourceByUserId(userId, defaultValue);
			return defaultValue;
		}
		return zoneUnitId.getAsInt();
	}

	/** 按 userId 反查区服；查不到返回 {@code null}。 */
	public Zone getZoneByUserId(long userId) {
		ZoneManager manager = requireManager();
		OptionalInt zoneUnitId = manager.getTopologySnapshot().unitIdOfUser(userId);
		if (zoneUnitId.isEmpty()) {
			return null;
		}
		for (Zone zone : manager.getZoneList()) {
			if (zone.getZoneUnitId() == zoneUnitId.getAsInt()) {
				return zone;
			}
		}
		return null;
	}

	/**
	 * 合服后「老区号」→ 本进程上可登录的目标区服 id；不是被合掉的区号、或目标单元在本进程没有活着的区服时
	 * 返回 {@code null}。
	 *
	 * <p><b>为什么按单元找、而不是「老区号 → 新区号」的直接映射</b>：合服后同一单元下的区服共享
	 * userId 区间（{@code isUserInZone} 是单元级的），所以该单元里任意一个活着的区服都能接收这个玩家；
	 * 具体落到哪个区取决于本进程上哪个区服活着，那是运行期状态，配置层不知道。
	 *
	 * <p><b>Silently 语义</b>：管理者没起来或查不到都返回 {@code null}，不抛 —— 登录路径要在
	 * 「区服不存在」时回明确的失败码，而不是把一次查询异常升级成登录异常。
	 */
	public Integer resolveZoneIdAfterMerge(int oldZoneId) {
		ZoneManager manager = readyManagerOrNull();
		if (manager == null) {
			return null;
		}
		OptionalInt targetResourceId = manager.getRedirectIndex().targetResourceIdOf(oldZoneId);
		if (targetResourceId.isEmpty()) {
			return null;
		}
		for (Zone zone : manager.getZoneList()) {
			if (zone.getZoneUnitId() == targetResourceId.getAsInt()) {
				return Integer.valueOf(zone.getZoneId());
			}
		}
		return null;
	}

	/**
	 * 按 userId 找"他所属单元里第一个区服"的 {@code host:port}（跨服/迁移用）。
	 *
	 * <p>三种结论分开返回（不合并成 {@code null}）：存在 / 可能不存在 / 不支持。
	 * 调用方要据此决定"重试"还是"报错"，合成一个 {@code null} 会让两者都变成"猜"。
	 */
	public BelongZoneHostPortResult getBelongFirstZoneHostPortInfoByUserId(long userId) {
		ZoneManager manager = readyManagerOrNull();
		if (manager == null) {
			return BelongZoneHostPortResult.mayNotExist();
		}
		OptionalInt zoneUnitId = manager.getTopologySnapshot().unitIdOfUser(userId);
		if (zoneUnitId.isEmpty()) {
			return BelongZoneHostPortResult.mayNotExist();
		}
		ZoneUnitConfig resourceConfig = manager.getZoneUnitConfig(zoneUnitId.getAsInt());
		if (resourceConfig == null) {
			return BelongZoneHostPortResult.mayNotExist();
		}
		List<ZoneConfig> zoneConfigList = resourceConfig.getZoneConfigList();
		if (zoneConfigList.isEmpty()) {
			return BelongZoneHostPortResult.mayNotExist();
		}
		// 归属改成 nodeId 之后，区服行不再带地址：地址从节点目录查（查不到就是「不存在」，
		// 不猜一个 host:port —— 猜错会把客户端引到别的进程）。
		Optional<String> tcpHostPort = manager.getTopologySnapshot()
				.nodeDirectory().tcpHostPortOf(resourceConfig.getNodeId());
		if (tcpHostPort.isEmpty()) {
			return BelongZoneHostPortResult.mayNotExist();
		}
		return BelongZoneHostPortResult.exists(tcpHostPort.get());
	}

	// ========== 以 Globally 结尾的历史别名（保留调用点，内部走上面同一套） ==========

	public int getZoneOpenDaysGlobally(int zoneUnitId, long timeMs) {
		ZoneUnitConfig resourceConfig = requireManager().getZoneUnitConfig(zoneUnitId);
		if (resourceConfig == null) {
			return 0;
		}
		return resourceConfig.getMinOpenDays(timeMs);
	}

	/**
	 * 某个区服的开服时间（<b>含已被合掉、{@code IsUsing=0} 的老区</b>）；查不到返回 {@code null}。
	 *
	 * <p>开服类循环活动应当用 {@code UserData.getZoneId()}（玩家原始区，注册时写入、登录不覆盖）
	 * 调本方法，而不是用单元级的 {@link #getZoneOpenDaysGlobally(int, long)} —— 后者在合服后会变。
	 */
	public Date getZoneOpenDateTimeGlobally(int zoneId) {
		return requireManager().getZoneOpenDateTime(zoneId);
	}

	/**
	 * 某个区服的开服天数（含已被合掉的老区），口径同 {@code ZoneOpenDays}；查不到返回 0。
	 *
	 * <p>与 {@link #getZoneOpenDaysGlobally(int, long)} 的区别：那个是「单元内最小开服天数」（合服会变），
	 * 这个是「某个具体区服（含老区）」的天数（合服不变），活动基准应当用后者。
	 */
	public int getZoneOpenDaysByZoneIdGlobally(int zoneId, long nowMs) {
		return requireManager().getZoneOpenDays(zoneId, nowMs);
	}

	public int getZoneUnitIdByZoneIdGlobally(Integer zoneId) {
		return getZoneUnitIdByZoneId(zoneId, zoneId);
	}

	public int getZoneDisplayIdByZoneIdGlobally(Integer zoneId) {
		return getZoneDisplayIdByZoneId(zoneId, zoneId);
	}

	public @Nullable Integer getZoneUnitIdGloballyByUserId(Long userId) {
		int zoneUnitId = getZoneUnitIdByUserId(userId, -1);
		return zoneUnitId <= 0 ? null : zoneUnitId;
	}

	public int getZoneUnitIdGloballyByUserIdNotNull(Long userId) {
		return getZoneUnitIdByUserId(userId, 0);
	}

	public List<Integer> getZoneUnitIdListGlobally() {
		return getZoneUnitIdList();
	}

	public int getZoneOpenDays(Zone zone, long timeMs) {
		return zone.getZoneConfig().getOpenDays(timeMs);
	}

	// ========== 观测 ==========

	/** 已成功完成的加载轮数（首次加载算第 1 轮）；热更没在跑时这个数不涨。 */
	public long getLoadRoundCount() {
		ZoneManager manager = this.manager;
		return manager == null ? 0L : manager.getLoadRoundCount();
	}

	// ========== 内部 ==========

	private ZoneManager requireManager() {
		ZoneManager manager = this.manager;
		if (manager == null) {
			throw new IllegalStateException("<ZoneService> 区服管理器尚未初始化："
					+ "先让基础设施链跑到 ZoneService.init()");
		}
		return manager;
	}

	private ZoneManager readyManagerOrNull() {
		ZoneManager manager = this.manager;
		if (manager == null || !manager.hasInited()) {
			return null;
		}
		return manager;
	}

	private void logMissingZone(Integer zoneId, int defaultValue) {
		MainLogger.defaultLog.warn(
				"<ZoneService> 查不到区服，返回默认值：zoneId={} defaultValue={}", zoneId, defaultValue);
	}

	private void logMissingResourceByUserId(Long userId, int defaultValue) {
		MainLogger.defaultLog.warn(
				"<ZoneService> 按 userId 查不到合服单元，返回默认值：userId={} defaultValue={}",
				userId, defaultValue);
	}

	/** 见 {@link #getBelongFirstZoneHostPortInfoByUserId(long)}。 */
	public static final class BelongZoneHostPortResult {

		public static final int STATE_EXISTS = 1;

		public static final int STATE_MAY_NOT_EXISTS = 2;

		public static final int STATE_UNSUPPORT = 3;

		public final String hostPort;

		public final int state;

		BelongZoneHostPortResult(String hostPort, int state) {
			this.hostPort = hostPort;
			this.state = state;
		}

		static BelongZoneHostPortResult exists(String hostPort) {
			return new BelongZoneHostPortResult(hostPort, STATE_EXISTS);
		}

		static BelongZoneHostPortResult mayNotExist() {
			return new BelongZoneHostPortResult("", STATE_MAY_NOT_EXISTS);
		}

		static BelongZoneHostPortResult unsupported() {
			return new BelongZoneHostPortResult("", STATE_UNSUPPORT);
		}
	}
}
