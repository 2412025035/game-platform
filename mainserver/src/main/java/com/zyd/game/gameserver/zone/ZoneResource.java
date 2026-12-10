package com.zyd.game.gameserver.zone;

import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.zone.config.ZoneMergeRecord;
import com.zyd.game.gameserver.zone.config.ZoneResourceConfig;
import com.zyd.game.misc.time.TimeParam;
import com.zyd.game.misc.time.TimeParamKey;
import com.zyd.game.misc.time.TimeParamProvider;
import com.zyd.game.redis.RedisNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * <b>一个合服单元（{@code ZoneResource}）的运行时对象</b>：持有该单元的配置快照、库/Redis 连接与在线用户索引。
 *
 * <p><b>为什么在线用户索引挂在单元上而不是进程上</b>：合服之后同一个物理服承载多个逻辑区，
 * 「这个人在哪个单元」决定了他用哪套库。把在线表放进程级会得到「跨单元串号」——
 * 查询能查到，但连接用的是错的库。
 *
 * <p><b>本类的在线表是唯一权威</b>（2026-12-01 起）：{@link Zone} 不再自持一份 map，
 * 所有登录/登出/查询都代理到这里。同一单元下的兄弟区服共享这一份表，
 * 条目上记录的 {@code loginZoneId} 决定他算哪个区的在线人数。
 *
 * <p><b>为什么配置是 {@code volatile}</b>：热更时单元配置一致就保留本对象、只换配置引用
 * （保留在线用户）；结构变了才销毁重建。{@code zonesOf} 是"按 zoneId 取本单元的活区服"的查询器，
 * 由管理者注入 —— 单元不持有区服列表，避免"单元 ↔ 区服"互相引用形成环。
 *
 * <p><b>关闭顺序</b>：先 {@code close()} 置位，再由上层按逆序回收连接。
 * 置位在前的理由是：关闭过程中若还有代码来取单元，应该看到「已关闭」而不是拿到一个马上就要销毁的对象。
 */
public class ZoneResource implements TimeParamProvider {

	private final AtomicBoolean isClosed = new AtomicBoolean(false);
	/**
	 * <b>在线表的唯一权威</b>：合服单元级一份，{@code userId -> 条目}。
	 *
	 * <p>值里带着 {@code loginZoneId}，是因为同一单元下的兄弟区服共享这张表，而
	 * 「这个人在本区登录还是在兄弟区登录」决定了他算哪个区的在线人数（{@code Zone#getOnlineUsers} 按它过滤）。
	 * 早先 {@code Zone} 与 {@code ZoneResource} 各存一份 map 并双写，两者之间存在短暂不一致窗口
	 * （一次 login 写完 A 还没写 B 时，两个读路径给出不同答案），2026-12-01 收敛到本类。
	 */
	private final ConcurrentHashMap<Long, OnlineEntry> onlineUsers = new ConcurrentHashMap<>();
	/**
	 * 按登录区号的人数计数，与 {@link #onlineUsers} 的写入在同一个 {@code compute} 回调里维护。
	 *
	 * <p><b>为什么计数不直接遍历 {@link #onlineUsers} 求 size</b>：区服心跳每 30 秒按区号取一次在线人数，
	 * 遍历全单元在线表是 O(在线人数)；计数是 O(1)。
	 *
	 * <p><b>为什么计数降到 0 也不从表里移除</b>：{@code ConcurrentHashMap#compute} 只对<b>同一个 userId</b>
	 * 互斥，不同 userId 的回调可以并行。若在「降到 0」时移除计数器，另一个线程可能已经拿着旧
	 * {@code AtomicInteger} 的引用并即将 {@code incrementAndGet()}，自增落在已脱离 map 的对象上，
	 * 该区人数从此永久少算。区号数量有上界（配置里的区服数），常驻零值条目不会无限增长。
	 */
	private final ConcurrentHashMap<Integer, AtomicInteger> countByZoneId = new ConcurrentHashMap<>();
	private final Function<Long, User> onlineUserGetter;
	private final Function<List<Integer>, List<Zone>> zonesOf;
	private volatile ZoneResourceConfig resourceConfig;

	public ZoneResource(ZoneResourceConfig resourceConfig, Function<List<Integer>, List<Zone>> zonesOf) {
		this.resourceConfig = Objects.requireNonNull(resourceConfig, "resourceConfig");
		this.zonesOf = Objects.requireNonNull(zonesOf, "zonesOf");
		this.onlineUserGetter = userId -> ZoneResource.this.getOnlineUser(userId);
	}

	public void close() {
		this.isClosed.compareAndSet(false, true);
	}

	public boolean isClosed() {
		return this.isClosed.get();
	}

	// ========== 配置视图 ==========

	public int getZoneResourceId() {
		return resourceConfig.getZoneResourceId();
	}

	public ZoneResourceConfig getResourceConfig() {
		return resourceConfig;
	}

	/** 热更保留本对象时换配置（只有管理者调）。 */
	void setResourceConfig(ZoneResourceConfig resourceConfig) {
		this.resourceConfig = Objects.requireNonNull(resourceConfig, "resourceConfig");
	}

	public List<Integer> getZoneIdList() {
		return resourceConfig.getZoneIdList();
	}

	/** 该单元下<b>活着</b>的区服（按配置里的 zoneId 顺序，找不到的跳过）。 */
	public List<Zone> getZoneList() {
		return zonesOf.apply(resourceConfig.getZoneIdList());
	}

	public Zone getFirstZone() {
		List<Zone> zoneList = getZoneList();
		return zoneList.isEmpty() ? null : zoneList.get(0);
	}

	/** 该单元下最早开服的那个区服；一个都没有时返回 {@code null}。 */
	public Zone getMinOpenZone() {
		Date resultDate = null;
		Zone resultZone = null;
		for (Zone zone : getZoneList()) {
			Date openDateTime = zone.getOpenDateTime();
			if (resultDate == null || resultDate.after(openDateTime)) {
				resultDate = openDateTime;
				resultZone = zone;
			}
		}
		return resultZone;
	}

	public List<String> getRedisNodeNameList() {
		return resourceConfig.getRedisNodeNameList();
	}

	public List<ZoneMergeRecord> getZoneMergeRecordList() {
		return resourceConfig.getZoneMergeRecordList();
	}

	public Date getMinOpenDate() {
		return resourceConfig.getMinOpenDate();
	}

	public Date getMinOpenDateTime() {
		return resourceConfig.getMinOpenDateTime();
	}

	public int getMinOpenDays() {
		return resourceConfig.getMinOpenDays();
	}

	public int getMinOpenDays(long timeMs) {
		return resourceConfig.getMinOpenDays(timeMs);
	}

	/**
	 * 时间参数
	 *
	 * @return
	 */
	public TimeParam getTimeParam() {
		TimeParam timeParam = new TimeParam();
		timeParam.put(TimeParamKey.OPEN_TIME, getMinOpenDateTime());
		return timeParam;
	}

	@Override
	public void exportTimeParam(TimeParam timeParams) {
		timeParams.put(TimeParamKey.OPEN_TIME, getMinOpenDateTime());
	}

	// ========== 用户情况 ==========

	/**
	 * 记录一次登录：{@code loginZoneId} 是他<b>从哪个区号进来</b>的。
	 *
	 * <p><b>计数为什么必须写在 {@code compute} 回调里</b>：同一个人可能先在本区登录、再从兄弟区登录
	 * （顶号/切区）。只有「读旧条目 + 写新条目 + 改两个计数」在同一个原子回调里，计数才不会漂：
	 * 首次放入 {@code +1}；切换登录区号时旧区 {@code -1}、新区 {@code +1}；同区重复登录计数不变。
	 * 如果先 {@code put} 再单独改计数，并发重复登录会让计数与表大小对不上，而这条路径不抛异常，
	 * 只表现为「在线人数越跑越多」。
	 */
	public void login(int zoneId, User user) {
		Objects.requireNonNull(user, "user");
		Long userId = Objects.requireNonNull(user.getIdKey(), "user.idKey");
		onlineUsers.compute(userId, (key, existing) -> {
			if (existing == null) {
				countOf(zoneId).incrementAndGet();
				return new OnlineEntry(user, zoneId);
			}
			if (existing.loginZoneId == zoneId) {
				// 同区重复登录（重连/顶号）：只换对象，不动计数
				return new OnlineEntry(user, zoneId);
			}
			countOf(existing.loginZoneId).decrementAndGet();
			countOf(zoneId).incrementAndGet();
			return new OnlineEntry(user, zoneId);
		});
	}

	/**
	 * 移除在线条目，并按<b>被移除条目</b>记录的登录区号减计数。
	 *
	 * <p><b>只在真的移除了条目时减</b>：重复 logout（踢人流程与断线回调可能各调一次）如果无条件减，
	 * 计数会漂成负数，而 {@code Zone#isClosed()} 是「计数 &lt;= 0」，负计数会让关服流程误判。
	 *
	 * <p><b>按 userId 移除，不校验 user 是否同一对象</b>：这与收敛前的 {@code map.remove(userId)} 一致。
	 * 旧会话迟到的 logout 会移除新会话的条目 —— 这是已知边界，改它需要同时改顶号流程（不在本次范围）。
	 */
	public void logout(User user) {
		if (user == null) {
			return;
		}
		Long userId = user.getIdKey();
		if (userId == null) {
			return;
		}
		OnlineEntry removed = onlineUsers.remove(userId);
		if (removed != null) {
			countOf(removed.loginZoneId).decrementAndGet();
		}
	}

	/** 单元级查询：这个人是否在线（不论从哪个兄弟区进来）。 */
	public User getOnlineUser(Long userId) {
		if (userId == null) {
			return null;
		}
		OnlineEntry entry = onlineUsers.get(userId);
		return entry == null ? null : entry.user;
	}

	/** 区级查询：仅当这个人<b>从该区号登录</b>时才返回。 */
	public User getOnlineUser(int zoneId, Long userId) {
		if (userId == null) {
			return null;
		}
		OnlineEntry entry = onlineUsers.get(userId);
		return entry != null && entry.loginZoneId == zoneId ? entry.user : null;
	}

	/** 某个登录区号的在线人数（未出现过该区号时返回 0）。 */
	public int getOnlineUserCount(int zoneId) {
		AtomicInteger count = countByZoneId.get(zoneId);
		return count == null ? 0 : count.get();
	}

	/** 某个登录区号下的在线用户快照。 */
	public List<User> getOnlineUsersOfZone(int zoneId) {
		List<User> result = new ArrayList<>();
		for (OnlineEntry entry : onlineUsers.values()) {
			if (entry.loginZoneId == zoneId) {
				result.add(entry.user);
			}
		}
		return result;
	}

	public Set<User> getOnlineUsers(Set<Long> userIds) {
		return userIds.stream().map(this::getOnlineUser).filter(Objects::nonNull).collect(Collectors.toSet());
	}

	/** 单元内全部在线用户（跨兄弟区服）。 */
	public Collection<User> getOnlineUsers() {
		List<User> result = new ArrayList<>(onlineUsers.size());
		for (OnlineEntry entry : onlineUsers.values()) {
			result.add(entry.user);
		}
		return result;
	}

	public List<Long> getOnlineUserIdList() {
		return new ArrayList<>(onlineUsers.keySet());
	}

	public Set<Long> getOnlineUserIdSet() {
		return new HashSet<>(onlineUsers.keySet());
	}

	public Function<Long, User> getOnlineUserGetter() {
		return onlineUserGetter;
	}

	private AtomicInteger countOf(int zoneId) {
		return countByZoneId.computeIfAbsent(Integer.valueOf(zoneId), key -> new AtomicInteger());
	}

	public boolean isUserInZone(long userId) {
		return this.getResourceConfig().isUserInZone(userId);
	}

	// ========== 资源 ==========

	public RedisNode getRedisNode(String redisNodeType) {
		return this.getResourceConfig().getRedisNode(redisNodeType);
	}

	// ========== 其他 ==========

	@Override
	public String toString() {
		StringBuilder builder = new StringBuilder();
		builder.append("ZoneResource[resourceId=");
		builder.append(this.getZoneResourceId());
		builder.append(", zoneIdList=");
		builder.append(this.getZoneIdList());
		builder.append("]");
		return builder.toString();
	}

	/**
	 * 在线表的值：<b>不可变</b>，整条替换而不是原地改字段。
	 *
	 * <p>不可变是 {@code onlineUsers.compute} 能安全读旧值的前提：回调里读到的 {@code existing}
	 * 不会被别的线程改掉，所以「旧区 {@code -1}、新区 {@code +1}」用的两个区号一定出自同一时刻的条目。
	 */
	private static final class OnlineEntry {

		private final User user;
		private final int loginZoneId;

		private OnlineEntry(User user, int loginZoneId) {
			this.user = user;
			this.loginZoneId = loginZoneId;
		}
	}
}
