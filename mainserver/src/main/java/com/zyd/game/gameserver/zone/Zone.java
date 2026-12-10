package com.zyd.game.gameserver.zone;

import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserService;
import com.zyd.game.gameserver.zone.config.ZoneConfig;
import com.zyd.game.gameserver.zone.config.ZoneMergeRecord;
import com.zyd.game.gameserver.zone.placement.ZoneScopeHandle;
import com.zyd.game.misc.time.TimeParam;
import com.zyd.game.misc.time.TimeParamKey;
import com.zyd.game.misc.time.TimeParamProvider;
import com.zyd.game.redis.RedisNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * <b>一个区服的运行期对象</b>：持有在线用户索引与它当前的配置快照。
 *
 * <p><b>为什么配置是 {@code volatile} 而不是 {@code final}</b>：热更时如果结构没变
 * （{@code ZoneConfig#isStructurallyConsistent}），管理者<b>保留本对象</b>、只把配置引用换成新的 ——
 * 保留在线用户是热更的全部意义。结构变了才销毁重建（见 {@code ZoneRuntimeCoordinator}）。
 *
 * <p><b>为什么不再继承一层"全局视图"</b>：早先 {@code Zone} 继承 {@code GlobalZoneWrapper}，
 * 委托给 {@code GlobalZoneImpl}（配置 + 单元 + attachedObject 三件套）。那层是为多服务复用准备的，
 * 本模块只有一种用法；2026-12-01 拍平后，本类直接持有配置与所属单元，少两层间接。
 *
 * <p><b>并发</b>：{@code zoneConfig} 是 {@code volatile}（整份替换，不原地改）；
 * 在线表在 {@link ZoneUnit} 上（{@code ConcurrentHashMap}）；{@code willDestroy} 是 CAS
 * （重复销毁只生效一次）。读路径不加锁。
 *
 * <p><b>本类不持有在线表</b>（2026-12-01 起）：早先本类与 {@link ZoneUnit} 各存一份
 * {@code ConcurrentHashMap<Long, User>} 并在 {@code login}/{@code logout} 里双写，两条写之间
 * 存在「A 已写入、B 尚未写入」的窗口，两个读路径会给出不同答案。现在唯一权威是单元上的那份表，
 * 本类的在线用户查询一律带 {@code zoneId} 过滤（「从本区号登录的才算本区在线」），
 * 从而保持收敛前「每个区各看自己那份 map」的对外口径不变。
 */
public class Zone implements TimeParamProvider {
	private final ZoneUnit zoneUnit;
	private final ZoneScopeHandle scopeHandle;
	private final Function<Long, User> onlineUserGetter;
	private final AtomicBoolean willDestroy = new AtomicBoolean(false);
	private volatile ZoneConfig zoneConfig;

	Zone(ZoneConfig zoneConfig, ZoneUnit zoneUnit) {
		this.zoneConfig = Objects.requireNonNull(zoneConfig, "zoneConfig");
		// 不允许为 null：在线表的唯一权威在单元上，缺了它连「本区在线人数」都算不出来。
		this.zoneUnit = Objects.requireNonNull(zoneUnit, "zoneUnit");
		this.scopeHandle = new ZoneScopeHandle(zoneUnit.getZoneUnitId(), zoneUnit);
		this.onlineUserGetter = userId -> Zone.this.getOnlineUser(userId);
	}

	// ========== 配置视图 ==========

	public int getZoneId() {
		return zoneConfig.getZoneId();
	}

	/** 对外展示名（可改，不参与目录版本）。 */
	public String getZoneName() {
		return zoneConfig.getName();
	}

	/** 对外展示编号；库里没配时回落到 {@code zoneId}。 */
	public int getZoneDisplayId() {
		return zoneConfig.getZoneDisplayId();
	}

	/**
	 * 用于存储的区编号：同一合服单元下的服返回同一个值（合服后它们共享数据）。
	 */
	public int getZoneUnitId() {
		return zoneConfig.getZoneUnitId();
	}

	public ZoneConfig getZoneConfig() {
		return zoneConfig;
	}

	/** 热更保留本对象时换配置（只有管理者调）。 */
	void setZoneConfig(ZoneConfig zoneConfig) {
		this.zoneConfig = Objects.requireNonNull(zoneConfig, "zoneConfig");
	}

	/** 开服时间，精确到时分秒。 */
	public Date getOpenDateTime() {
		return zoneConfig.getOpenDateTime();
	}

	/** 开服日期，精确到天。 */
	public Date getOpenDate() {
		return zoneConfig.getOpenDate();
	}

	/** 开服天数（未到开服时间返回 0）。 */
	public int getOpenDays() {
		return zoneConfig.getOpenDays();
	}

	public RedisNode getRedisNode(String redisNodeType) {
		return zoneConfig.getResourceConfig().getRedisNode(redisNodeType);
	}

	/** 是否已进入"即将关闭"状态：销毁开始后为 {@code true}，业务应停止往里投新活。 */
	public boolean isWillDestroy() {
		return willDestroy.get();
	}

	/** 标记"即将关闭"；返回 {@code true} 表示本次是第一次标记。 */
	boolean setWillDestroy() {
		return willDestroy.compareAndSet(false, true);
	}

	/**
	 * 时间参数
	 *
	 */
	public TimeParam getTimeParam() {
		TimeParam timeParam = new TimeParam();
		timeParam.put(TimeParamKey.OPEN_TIME, getOpenDateTime());
		return timeParam;
	}

	public void exportTimeParam(TimeParam timeParams) {
		timeParams.put(TimeParamKey.OPEN_TIME, getOpenDateTime());
	}

	/**
	 * 关掉本区服：踢掉仍挂在这里的在线用户。
	 *
	 * <p>契约（销毁顺序依赖它）：<b>幂等且不阻塞</b> —— 管理者先调它，再轮询 {@link #isClosed()}
	 * 最多 20 秒。在 {@code close()} 里等网络或等锁会让整个关服卡在那 20 秒上。
	 */
	public void close() {
		for (Long userId : onlineUserIdsToKickOnClose()) {
			UserService.instance.kickOutUser4ZoneDestroy(userId);
		}
	}

	/**
	 * 关服时要踢的 userId 集合 —— <b>只含从本区号登录的用户</b>，兄弟区的在线用户由他们自己的
	 * {@code Zone#close} 负责。
	 *
	 * <p>把「选出谁」与「真的踢」拆开，是因为 {@code UserService} 是进程单例：它一被引用就会去读
	 * {@code ServerEngine} 配置，用例里拿不到引擎。用例只验证选择口径（{@code onlineUserIdsToKickOnClose}），
	 * 真正的踢人动作交给生产环境。
	 */
	List<Long> onlineUserIdsToKickOnClose() {
		List<Long> userIds = new ArrayList<>();
		for (User user : getOnlineUsers()) {
			userIds.add(user.getIdKey());
		}
		return userIds;
	}

	/** "已彻底关完"：本区登录的在线用户已清空。 */
	public boolean isClosed() {
		return getOnlineUserCount() <= 0;
	}

	// ========== 用户情况 ==========

	public boolean isUserFull() {
		return getOnlineUserCount() >= this.getZoneConfig().getMaxOnlineCount();
	}

	/** 登录：把条目写进单元的在线表，并记下登录区号是本区。 */
	public void login(User user) {
		zoneUnit.login(getZoneId(), user);
	}

	/** 登出：从单元的在线表移除（按 userId，见 {@link ZoneUnit#logout(User)} 的边界说明）。 */
	public void logout(User user) {
		zoneUnit.logout(user);
	}

	/** 仅当这个人从本区号登录时返回；兄弟区的在线用户查不到（与收敛前每个区各一份表的口径一致）。 */
	public User getOnlineUser(Long userId) {
		return zoneUnit.getOnlineUser(getZoneId(), userId);
	}

	/** 本区登录的在线用户快照（不含兄弟区）。 */
	public Collection<User> getOnlineUsers() {
		return new ArrayList<>(zoneUnit.getOnlineUsersOfZone(getZoneId()));
	}

	public Function<Long, User> getOnlineUserGetter() {
		return onlineUserGetter;
	}

	public boolean isOpen() {
		return System.currentTimeMillis() >= this.getZoneConfig().getOpenDateTime().getTime();
	}

	public boolean isUserInZone(long userId) {
		return this.getZoneConfig().getResourceConfig().isUserInZone(userId);
	}

	public int getOnlineUserCount() {
		return zoneUnit.getOnlineUserCount(getZoneId());
	}

	// ========== 资源 ==========

	/**
	 * 本服所属的合服单元。<b>交接（切主）后访问会抛</b>：{@code ZoneUnit.isClosed()}
	 * 表示"本进程已不再持有该单元"，继续读写旧单元会与新的持有者双写。
	 * <p>
	 * 注意不要用 {@link Zone#isClosed()} 做这个判断 —— 那个语义是"本区在线用户已清空"，
	 * 空区服恒为 true，与交接无关。
	 *
	 * @throws IllegalStateException 该单元已交接给其它进程
	 */
	public ZoneUnit getZoneUnit() {
		return scopeHandle.resource();
	}

	/** 本服所属单元的句柄（交接后 {@link ZoneScopeHandle#resource()} 会抛）。 */
	public ZoneScopeHandle getScopeHandle() {
		return scopeHandle;
	}

	// ========== 其他 ==========

	@Override
	public String toString() {
		StringBuilder builder = new StringBuilder();
		builder.append("Zone[zoneId=");
		builder.append(getZoneId());
		builder.append(", name=");
		builder.append(getZoneName());
		builder.append(", zoneUnitId=");
		builder.append(getZoneUnitId());
		builder.append("]");
		return builder.toString();
	}

	/**
	 * 是否区服合并过
	 *
	 * @return true 合并过
	 */
	public boolean isZoneMerge() {
		int zRid = this.zoneUnit.getZoneUnitId();

		try {
			List<ZoneMergeRecord> zoneMergeRecordList = this.zoneUnit.getResourceConfig()
					.getZoneMergeRecordList();
			return zoneMergeRecordList.stream()
					.anyMatch(zoneMergeRecord -> Objects.equals(zoneMergeRecord.toZoneRId, zRid));
		} catch (Exception e) {
			// 太多链式调用, 没有判断 npe
			MainLogger.defaultLog.error("<Zone> isZoneMerge error. 判断区服合并报错. this.zRid = {}", zRid, e);
			return false;
		}

	}
}
