package com.zyd.game.gameserver.user;

import com.zyd.game.gameserver.config.AppConfig;
import com.zyd.game.gameserver.constant.UserPropKey;
import com.zyd.game.gameserver.user.cache.OfflineUserCache;
import com.zyd.game.gameserver.user.cache.OnlineUserRegistry;
import com.zyd.game.gameserver.user.record.UserDrainOnShutdown;
import com.zyd.game.gameserver.user.record.UserOnlineRecord;
import com.zyd.game.gameserver.user.record.UserOnlineSaveRetryQueue;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * 在线用户表 + 离线用户缓存的所有权入口。
 *
 * <p><b>两类状态，两条生命周期</b>：
 * <ul>
 *   <li>在线表（{@link OnlineUserRegistry}）：只放「当前登录着」的用户，{@code login} 用
 *       {@code putIfAbsent} 保证同一 userId 不能重复在线（重复登录按「被顶号」拒绝）；</li>
 *   <li>离线缓存（{@link OfflineUserCache}）：只放「已下线、可复用」的用户，
 *       过期与容量挤出会<b>销毁</b>对象，显式 {@code remove}（换机器复用）不销毁。</li>
 * </ul>
 *
 * <p><b>为什么在线表的摘除必须按值</b>：见 {@link OnlineUserRegistry#unregister} 的说明 ——
 * 迟到的旧会话关闭不能抹掉新会话的在线登记。
 *
 * <p>并发：在线表由 {@code ConcurrentHashMap} 保证；离线缓存的互斥在
 * {@link OfflineUserCache} 内部（锁对象是缓存实例），
 * 锁顺序与重入风险见 {@code mainserver/docs/lifecycle-and-concurrency.md}。
 */
public class UserManager {

	public static final UserManager instance = new UserManager();

	private final OnlineUserRegistry onlineUsers = new OnlineUserRegistry();
	private final OfflineUserCache offlineUserCache;

	private UserManager() {
		long expiredTimeMS = Long.parseLong(AppConfig.get("OfflineUserCacheExpiredTimeMS"));
		int offlineUserCacheSize = Integer.parseInt(AppConfig.get("OfflineUserCacheSize"));
		this.offlineUserCache = new OfflineUserCache(offlineUserCacheSize, expiredTimeMS);
	}

	public void init() {
	}
	
	public void destroy() {
	}

	public UserImpl getOnlineUserByUserId(Long userId) {
		return onlineUsers.get(userId);
	}
	
	public boolean isOnline(Long userId){
		return onlineUsers.isOnline(userId);
	}
	
	public int getOnlineUserCount() {
		return onlineUsers.size();
	}

	public List<User> getOnlineUserList() {
		return onlineUsers.snapshot();
	}
	
	public UserImpl takeOfflineUser(Long userId, String preMachineLocationInfo) {
		return offlineUserCache.takeOut(userId, currentMachineLocation(), preMachineLocationInfo);
	}

	/**
	 * 「本机在哪」—— 用于判断离线缓存里的用户对象能否<b>同机复用</b>。
	 *
	 * <p><b>为什么不再问 userjob</b>：外部实现调的是
	 * {@code getUserJobClient().getMachineLocationInfo()}，而这条调用就在登录主路径上
	 * （{@code doRegisterLocal} → {@code takeOfflineUser}）；没有 userjob 客户端时它抛 NPE，
	 * 客户端收到 {@code 2003 区服关闭}（2026-10-30 实测）。userjob 已于 2026-11-16 删除。
	 *
	 * <p><b>为什么这样等价</b>：`javap` 反编译外部 {@code getMachineLocationInfo()} 得到的实现是
	 * {@code return userJobClientConfig.machineIdentifier}，而装配时传进去的 {@code machineIdentifier}
	 * 就是 {@code HostPortConfig.getHostPort4RequestExecutor()}（同一个 {@code Host:Port}）。
	 * 所以这里直接取同一个值，与外部路径上的结果<b>逐字符相同</b>，不是「看起来差不多」。
	 */
	private static String currentMachineLocation() {
		return HostPortConfig.getHostPort4RequestExecutor();
	}

	public void prune(){
		offlineUserCache.prune();
	}
	
	public void putBackOfflineUser(UserImpl user) {
		offlineUserCache.putBack(user);
	}

	public void removeOfflineUsers(Collection<Long> userIds) {
		offlineUserCache.remove(userIds);
	}

	public void removeOfflineUsersCache(Collection<Long> userIds, UserPropKey userPropKey) {
		offlineUserCache.removeProp(userIds, userPropKey);
	}

	public void clearOfflineCache() {
		offlineUserCache.clear();
	}

	public boolean login(UserImpl user) {
		return onlineUsers.register(user);
	}

	/**
	 * 摘除在线登记。<b>按值摘除</b>：只有表里存的确实是这个对象时才摘。
	 *
	 * <p>返回 {@code false} 表示这次关闭是迟到/重复的（用户已重新登录，表里换成了别的对象或已被别人摘走），
	 * 调用方必须跳过后续的「标离线 + 放回离线缓存」—— 否则会把新会话的用户对象写入离线缓存并标记离线。
	 *
	 * @return {@code true} 表示真的摘掉了，调用方可以继续做离线化
	 */
	public boolean logout(UserImpl user) {
		return onlineUsers.unregister(user);
	}

	public List<Long> getOfflineUserIds(){
		return offlineUserCache.ids();
	}

	/**
	 * 关服排空：对当前在线用户逐个执行「在线记录保存」，返回可读摘要。
	 *
	 * <p>为什么放在这里而不是生命周期观察者：保存动作要用到包内可见的
	 * {@code UserOnlineRecord}，而观察者在另一个包。
	 *
	 * <p>失败与超时的语义见 {@link UserDrainOnShutdown}：单用户失败不中断，超时只控制「是否开始下一个」。
	 */
	public String drainOnlineUsersForShutdown(long timeoutMs) {
		List<UserImpl> online = new ArrayList<UserImpl>();
		for (User user : onlineUsers.snapshot()) {
			if (user instanceof UserImpl) {
				online.add((UserImpl) user);
			}
		}
		UserDrainOnShutdown.Result result = UserDrainOnShutdown.drain(online, user -> {
			UserOnlineRecord record = user.getUserPropDirectly(UserPropKey.USER_ONLINE_RECORD);
			if (record != null) {
				record.save();
			}
		}, timeoutMs);
		return result.describe();
	}

	/**
	 * 按合服单元排空在线用户（M1 切主排空用）：只保存属于 {@code unitId} 的在线用户，
	 * 不触发其他单元的在线记录保存。
	 */
	public String drainOnlineUsersForUnit(int unitId, long timeoutMs) {
		List<UserImpl> online = new ArrayList<UserImpl>();
		com.zyd.game.gameserver.zone.config.ZoneTopologySnapshot topology =
				com.zyd.game.gameserver.zone.ZoneService.instance.getTopologySnapshot();
		for (User user : onlineUsers.snapshot()) {
			if (user instanceof UserImpl impl
					&& topology.unitIdOfUserAnywhere(impl.getIdKey()).orElse(-1) == unitId) {
				online.add(impl);
			}
		}
		UserDrainOnShutdown.Result result = UserDrainOnShutdown.drain(online, user -> {
			UserOnlineRecord record = user.getUserPropDirectly(UserPropKey.USER_ONLINE_RECORD);
			if (record != null) {
				record.save();
			}
		}, timeoutMs);
		return result.describe();
	}

	/**
	 * 关服时对「之前写失败、还在重试队列里」的日在线秒数再试一次（有界）。
	 *
	 * <p><b>为什么单独一个方法</b>：排空只处理<b>此刻还在线</b>的人；已经注销、但保存失败进了队列的人
	 * 不在排空范围内。关服是最后一次机会 —— 之后进程结束，队列里的东西就没了。
	 *
	 * <p>每次失败都已经在队列里记过 WARN（含 userId / 原因），这里只回一个数量供调用方记一行总结。
	 *
	 * @return 仍未能补写的用户数（{@code 0} = 队列已清空）
	 */
	public int retryPendingOnlineSaves() {
		// 关服路径用「全量 + 2 秒预算」：这里没有「不能拖慢某个玩家注销」的顾虑，
		// 但关服本身要尽快结束（见队列的 SHUTDOWN_RETRY_DEADLINE_MS）。
		UserOnlineSaveRetryQueue.retryPendingAll(UserOnlineSaveRetryQueue.SHUTDOWN_RETRY_DEADLINE_MS);
		return UserOnlineSaveRetryQueue.pendingUsers();
	}
}
