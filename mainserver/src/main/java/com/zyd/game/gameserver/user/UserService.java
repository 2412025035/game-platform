package com.zyd.game.gameserver.user;

import com.zyd.game.base.util.Collects;
import com.zyd.game.gameserver.config.ConfigCaches;
import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.gameserver.constant.UserPropKey;
import com.zyd.game.gameserver.db.shard.ShardRouters;
import com.zyd.game.gameserver.db.shard.UserShardCatalog;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.user.job.LocalUserJob;
import com.zyd.game.gameserver.user.job.LocalUserJob4User;
import com.zyd.game.gameserver.user.job.SimpleCannotDropLocalUserJob;
import com.zyd.game.gameserver.user.job.SessionHelper;
import com.zyd.game.gameserver.user.playstate.OwnerPlayStates;
import com.zyd.game.gameserver.user.playstate.PlayStateService;
import com.zyd.game.gameserver.user.record.UserLoginRecord;
import com.zyd.game.gameserver.user.record.UserOnlineRecord;
import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.gameserver.zone.ZoneUnit;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.gameserver.zone.config.ZoneUnitConfig;
import com.zyd.game.misc.config.PackageStateConfig;
import com.zyd.game.misc.consts.CommonConfigKeys;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

public class UserService {

	public static final UserService instance = new UserService();

	private final Set<Long> cheatUserIds = Collections.newSetFromMap(new ConcurrentHashMap<>());
	private final boolean enableAntiAddiction = initEnableAntiAddiction();
	private final Consumer<Long> nothingToDo4OfflineUser;
	private final Function<Long, User> onlineUserGetterInCurrentProcess;

	private UserService() {
		this.nothingToDo4OfflineUser = userId -> {
		};
		this.onlineUserGetterInCurrentProcess = userId -> UserService.this.getOnlineUserByUserId(userId);
	}

	public OwnerPlayStates getUserPlayStates(User user) {
		return user.getUserPropNotNull(UserPropKey.USER_PLAY_STATES, _user -> {
			return PlayStateService.instance.getUserPlayStates(_user.getId());
		});
	}

	public List<Long> clearCheatUserIds() {
		List<Long> oldCheatUserIds = new ArrayList<>(cheatUserIds);
		this.cheatUserIds.clear();
		return oldCheatUserIds;
	}

	public void addCheatUserIds(List<Long> userIds) {
		cheatUserIds.addAll(userIds);
	}

	public void removeCheatUserIds(List<Long> userIds) {
		cheatUserIds.removeAll(userIds);
	}

	public List<Long> getCheatUserIds() {
		return new ArrayList<>(cheatUserIds);
	}

	public boolean isCheatUser(Long userId) {
		return cheatUserIds.contains(userId);
	}

	/**
	 * 防沉迷的<b>业务闸门</b>：<b>入口保留、暂不实现</b>（2026-11-10 用户拍板）。
	 *
	 * <p>它控制 {@link #isForbiddenByAddiction} 与 {@link #getIncomeDamageRate4Addiction} ——
	 * 也就是「未成年人的收入 / 伤害要不要受限」。现在恒 {@code false}：两个方法直接返回「不限制」。
	 * <b>原实现</b>是读 {@code AppConfig.get("EnableAntiAddiction")}、缺省 {@code false}
	 * （原注释：「默认不开启，目前只有版署版才要加防沉迷」）；那段代码已删除，
	 * 因为留着注释掉的配置读取会让人以为「配了就会生效」—— 而它根本不会被执行。
	 *
	 * <p><b>实现时先解决一件事</b>：踢人那边还有一把<b>独立</b>的开关
	 * （{@code UserAddictionKickOutScheduler#isEnableAddictionManager()}，读公共配置
	 * {@code EnableAddictionManager}）。只开一把的后果是「会踢人但不限制收入/伤害」或反之，
	 * 而两条日志都不报错 —— 真要做这个功能时先统一成一把，再补判据。
	 */
	private boolean initEnableAntiAddiction() {
		return false;
	}

    /**
     * 某个合服单元下全部玩家库里的「非严格在线用户」。
     *
     * <p>与单人路由同源：目标列表来自 {@link UserShardCatalog#targetIdsOfUnit(int)}，
     * 不再由调用方自己遍历 {@code DbGroup.getDbs()} 或 {@code ZoneUnit.getZoneDb()}。
     *
     * @param unitId 合服单元（本机承载）
     */
    public List<Long> selectOnLineUserWithNotStrict(int unitId) {
        return selectOnLineUserWithNotStrict(userCatalog(), unitId);
    }

    static List<Long> selectOnLineUserWithNotStrict(UserShardCatalog catalog, int unitId) {
        List<Long> result = new ArrayList<>();
        for (String targetId : catalog.targetIdsOfUnit(unitId)) {
            result.addAll(UserDAO.selectOnLineUserWithNotStrict(catalog.databaseFor(targetId)));
        }
        return result;
    }
	/**
	 * @param userId
	 * @return 如果不在线，返回null
	 */
	public User getOnlineUserByUserId(Long userId) {
		return UserManager.instance.getOnlineUserByUserId(userId);
	}

    public void consumerUsersByUserIds(Collection<Long> userIds, Consumer<User> userConsumer) {
        if (Collects.isEmpty(userIds)) return;
        UserManager userManager = UserManager.instance;
        for (Long userId : userIds) {
            UserImpl user = userManager.getOnlineUserByUserId(userId);
            if (user == null) {
                continue;
            }
            userConsumer.accept(user);
        }
    }

    public Collection<User> getOnlineUsersByUserIds(Collection<Long> userIds) {
        if (Collects.isEmpty(userIds)) return Collections.emptyList();
        UserManager userManager = UserManager.instance;
        List<User> users = null;
        int skipSize = 0;
        for (Long userId : userIds) {
            UserImpl user = userManager.getOnlineUserByUserId(userId);
            if (user == null) {
                skipSize++;
                continue;
            }
            if (users == null) users = new ArrayList<>(userIds.size() - skipSize);
            users.add(user);
        }
        return users == null ? Collections.emptyList() : users;
    }

	public Set<Long> getOnlineUserIds(Collection<Long> userIds) {
		if (userIds == null || userIds.isEmpty()) {
			return Collections.emptySet();
		}
		Set<Long> onlineUIds = new HashSet<>();
		for (Long userId : userIds) {
			if (UserManager.instance.isOnline(userId)) {
				onlineUIds.add(userId);
			}
		}
		return onlineUIds;
	}

	public boolean isOnline(Long userId) {
		return UserManager.instance.isOnline(userId);
	}
	public int getOnlineUserCount() {
		return UserManager.instance.getOnlineUserCount();
	}

	public List<Long> getOnlineUserIdList() {
		List<User> onlineUserList = UserManager.instance.getOnlineUserList();
		List<Long> resultList = new ArrayList<>();
		for (User user : onlineUserList) {
			resultList.add(user.getIdKey());
		}
		return resultList;
	}

	public Collection<User> getOnlineUsers() {
		return UserManager.instance.getOnlineUserList();
	}

	public Function<Long, User> getOnlineUserGetterGlobally() {
		return onlineUserGetterInCurrentProcess;
	}

	/**
	 * 获取玩家的连续登录天数
	 * @param user 玩家对象
	 * @return 连续登录天数
	 */
	public int getConsecutiveLoginDays(User user) {
		return UserLoginRecord.getUserLoginRecord(user).getConsecutiveLoginDays();
	}

	public int getCumulatedLoginDays(User user) {
		return UserLoginRecord.getUserLoginRecord(user).getCumulatedLoginDays();
	}

	public int getLoginDays(User user, long startTimeMS) {
		return UserLoginRecord.getUserLoginRecord(user).getLoginDays(startTimeMS);
	}

	public int getLoginDays(User user, long startTimeMS, long endTimeMS) {
		return UserLoginRecord.getUserLoginRecord(user).getLoginDays(startTimeMS, endTimeMS);
	}

	public boolean hasLoginAtTheDay(User user, long timeMS) {
		return UserLoginRecord.getUserLoginRecord(user).hasLoginAtTheDayWithMark(timeMS);
	}

	public UserData getUserData(User user) {
		return UserData.getUserData(user);
	}

	public UserData getUserDataMaybeNull(User user) {
		return UserData.getUserDataMaybeNull(user);
	}

	public UserData getUserData(long userId) {
		return UserDAO.selectUserData(UserDAO.userDataCatalog(), userId);
	}

	public Map<Long, UserData> getUserDataMap(ZoneUnit zoneUnit, List<Long> userIdList) {
		if (Collects.isEmpty(userIdList)) {
			return Collections.emptyMap();
		}
		for (Long userId : userIdList) {
			if (!zoneUnit.isUserInZone(userId)) {
				return Collections.emptyMap();
			}
		}
		List<UserData> userDataList = UserDAO.selectUserDatas(UserDAO.userDataCatalog(), userIdList);
		return userDataList.stream().collect(Collectors.toMap(UserData::getUserId, Function.identity()));
	}

	public Date getUserLatestLogoutTime(long userId) {
		UserData userData = getUserData(userId);
		if (userData == null) {
			return new Date();
		}
		return userData.getLatestLogoutTime();
	}

	public List<Long> getUserIdsWithTimeLimit(Collection<Long> userIds, long timeMsLimit) {
		if (userIds == null || userIds.isEmpty()) {
			return new ArrayList<>();
		}
		// 分片列表与单用户路由同源：RouteTableUserShardCatalog 的 targetOf 就是
		// UserDbRouteTable.userDbAliasOfUser 的同一份映射，不再用 DbGroup.getDbs() 推导。
		UserShardCatalog catalog = userCatalog();
		Map<String, List<Long>> userIdsByTarget = new LinkedHashMap<>();
		for (Long userId : userIds) {
			if (userId == null) {
				continue;
			}
			userIdsByTarget.computeIfAbsent(catalog.targetOf(userId), ignored -> new ArrayList<>())
					.add(userId);
		}
		List<Long> result = new ArrayList<>();
		for (Map.Entry<String, List<Long>> entry : userIdsByTarget.entrySet()) {
			result.addAll(UserDAO.selectLatestLoginUserIds(
					catalog.databaseFor(entry.getKey()), timeMsLimit, entry.getValue()));
		}
		return result;
	}

	public boolean isEnableAntiAddiction() {
		return enableAntiAddiction;
	}

	public boolean isForbiddenByAddiction(User user) {
		if (!enableAntiAddiction) {
			return false;
		}
		UserData userData = getUserData(user);
		if (userData.isAdult()) {
			return false;
		}
		int addictionSeconds = userData.getAddictionSeconds();
		return addictionSeconds >= UserConst.ADDICTION_ZERO_INCOME_START_TIME_S;
	}

	public double getIncomeDamageRate4Addiction(User user) {
		if (!enableAntiAddiction) {
			return 1;
		}
		UserData userData = getUserData(user);
		if (userData.isAdult()) {
			return 1;
		}
		int addictionSeconds = userData.getAddictionSeconds();
		if (addictionSeconds >= UserConst.ADDICTION_ZERO_INCOME_START_TIME_S) {
			return 0;
		} else if (addictionSeconds >= UserConst.ADDICTION_HALF_INCOME_START_TIME_S) {
			return 0.5;
		}
		return 1;
	}

	public boolean kickOutUser4Amdin(Long userId, String kickOutPrompt) {
		return kickOutUser(userId, kickOutPrompt, true);
	}

	/**
	 * 归属迁移/排空时断开旧主上的连接，但<b>不撤销登录 token</b>：
	 * 新主接管后玩家仍需用同一凭证重连，这不是封号或管理员注销。
	 * 旧进程的用户对象仍不可复用，避免新主加载后旧对象又回到离线缓存。
	 */
	public boolean kickOutUserForPlacementDrain(Long userId, String kickOutPrompt) {
		return kickOutUser(userId, kickOutPrompt, false);
	}

	private boolean kickOutUser(Long userId, String kickOutPrompt, boolean revokeSession) {
		UserImpl user = UserManager.instance.getOnlineUserByUserId(userId);
		if (user == null) {
			if (revokeSession) {
				// 离线不等于没有有效会话：si_ 可能仍指向断线前的 token。管理员踢人/封禁必须一并撤销，
				// 否则玩家可在 TTL 内直接重连。返回值仍为 false，保持 GM“当前不在线”的既有语义。
				SessionHelper.revokeStoredSession(userId);
			}
			return false;
		}
		if (revokeSession) {
			// 显式安全事件必须撤销 token；普通断线与迁移排空不能走这个分支。
			// 先撤销再占用 willLogout：Redis 失败时不消耗踢人状态，运维可以重试；异常由 RPC 记为执行失败。
			SessionHelper.revokeCurrentSession(user);
		}
		if (user.setWillLogout()) {
			user.setUnreusable();// 管理员踢人/迁移接管后，旧对象均不再重用
			UserHandler.instance.kickOutSession(user, user.getId(), UserConst.SESSION_CLOSE_REASON_ADMIN_KICK_OUT, kickOutPrompt, true);
			return true;
		}
		return false;
	}

	/**
	 * 配置更新后把<b>全部在线用户</b>踢下线，让他们重新登录以获取新版本的配置。
	 *
	 * <p><b>为什么必须踢</b>：玩家对象里的属性是从旧配置派生的（缓存表、派生值、战斗参数……），
	 * 只刷新进程缓存而不踢人，会让同一条会话里同时存在「旧派生值」与「新配置」——
	 * 这种状态既不能靠日志发现，也不能靠重连修复，只能靠重启。
	 *
	 * <p><b>调用顺序是硬要求</b>：<b>先</b>刷新进程缓存、<b>再</b>踢人。反过来的话，
	 * 玩家重连进来的那一刻拿到的仍是旧配置（刷新还没做完），于是这次发布等于没生效，
	 * 而运维看到的是「命令成功了、人也掉了」。
	 *
	 * <p><b>为什么复用 {@link #kickOutUser4ConfigUpdate(Long)} 而不是在这里复制循环体</b>：
	 * 单个踢人与批量踢人必须走同一条关闭路径（同样的 reason、同样的 unreusable 处置），
	 * 两处各写一份必然漂移 —— 漂移的表现是「GM 单个踢人正常、配置更新踢人后对象被复用」。
	 *
	 * @return 真正被踢下线的用户数（并发下线/已在关闭中的用户不算）
	 */
	public int kickOutAllOnlineUsersForConfigUpdate() {
		int kicked = 0;
		for (Long userId : getOnlineUserIdList()) {
			if (kickOutUser4ConfigUpdate(userId)) {
				kicked++;
			}
		}
		return kicked;
	}

	/**
	 * 单个用户因配置更新被踢下线。
	 *
	 * <p><b>为什么不复用 {@link #kickOutUser4Amdin(Long, String)}</b>：关闭原因（{@code closeReason}）
	 * 是写进日志与会话事件的<b>线上可读取值</b>，配置更新踢人必须能与管理员的违规踢人分开统计
	 * （见 {@code UserConst.SESSION_CLOSE_REASON_CONFIG_UPDATED} 的注释）。
	 *
	 * <p><b>为什么这里也 {@code setUnreusable()}</b>：与管理员踢人同一条理由 ——
	 * 这个对象里的状态是按旧配置算出来的，放进离线缓存被下次登录复用，就会带着旧派生值上线。
	 * 对照 {@link #kickOutUser4ZoneDestroy(Long)}：那是受控关服、配置没变，所以刻意保留复用。
	 */
	public boolean kickOutUser4ConfigUpdate(Long userId) {
		UserImpl user = UserManager.instance.getOnlineUserByUserId(userId);
		if (user != null && user.setWillLogout()) {
			user.setUnreusable();
			UserHandler.instance.kickOutSession(user, user.getId(),
					UserConst.SESSION_CLOSE_REASON_CONFIG_UPDATED,
					UserConst.KICK_OUT_PROMPT_CONFIG_UPDATED, true);
			return true;
		}
		return false;
	}

	public boolean kickOutUser4ZoneDestroy(Long userId) {
		UserImpl user = UserManager.instance.getOnlineUserByUserId(userId);
		if (user != null && user.setWillLogout()) {
			// 这里**刻意不**调 setUnreusable()：区服销毁是受控关闭，用户对象按原样放回离线缓存，
			// 下次登录可复用（对照 kickOutUser4Amdin：管理员踢人后不再复用旧对象）。
			// 要改成「区服销毁也销毁对象」，先确认重登路径能接受属性已被 close —— 见
			// OfflineUserCacheLifecycle：不可复用的对象在 putBack 时就被销毁，不会进缓存。
			UserHandler.instance.kickOutSession(user, user.getId(), UserConst.SESSION_CLOSE_REASON_ZONE_CLOSE, UserConst.KICK_OUT_PROMPT_ZONE_CLOSE, false);
			return true;
		}
		return false;
	}

	public void removeOfflineUsers(Collection<Long> userIds) {
		UserManager.instance.removeOfflineUsers(userIds);
	}

	/**
	 * 关服排空：把在线用户的在线记录刷一遍，返回可读摘要（给关闭流程记日志用）。
	 *
	 * <p>调用时机：**停止接受新登录之后、销毁区服/数据库之前**。顺序反了的话，
	 * 保存会打在已经关掉的连接池上（现象是每人一条保存失败）。
	 *
	 * @param timeoutMs 开始下一个保存的预算（不是单次保存的硬超时，见 {@code UserDrainOnShutdown}）
	 */
	public String drainOnlineUsersForShutdown(long timeoutMs) {
		return UserManager.instance.drainOnlineUsersForShutdown(timeoutMs);
	}

	/**
	 * 关服时对「之前写失败、还在重试队列里」的日在线秒数再试一次（有界，见
	 * {@code UserOnlineSaveRetryQueue}）。
	 *
	 * <p>与 {@link #drainOnlineUsersForShutdown} 的分工：排空管「此刻还在线」的人，
	 * 本方法管「已经注销但当时写失败」的人 —— 两者都要在关服时收一遍。
	 *
	 * @return 仍未能补写的用户数（{@code 0} = 队列已清空）
	 */
	public int retryPendingOnlineSaves() {
		return UserManager.instance.retryPendingOnlineSaves();
	}

	public void removeOfflineUsersCache(Collection<Long> userIds, UserPropKey userPropKey) {
		UserManager.instance.removeOfflineUsersCache(userIds, userPropKey);
	}

	public void clearOfflineCache() {
		UserManager.instance.clearOfflineCache();
	}

	public void runIfOnlineInCurrentProcess(Long userId, Consumer<User> onlineExecutor) {
		this.runIfOnline(userId, onlineUserGetterInCurrentProcess, onlineExecutor);
	}

	public void runIfOnlineInZoneUnit(Long userId, ZoneUnit zoneUnit, Consumer<User> onlineExecutor) {
		this.runIfOnline(userId, zoneUnit.getOnlineUserGetter(), onlineExecutor);
	}

	public void runIfOnlineInZone(Long userId, Zone zone, Consumer<User> onlineExecutor) {
		this.runIfOnline(userId, zone.getOnlineUserGetter(), onlineExecutor);
	}

	public void runIfOnline(Long userId, Function<Long, User> onlineUserGetter, Consumer<User> onlineExecutor) {
		this.runIfOnlineOrOffline(userId, onlineUserGetter, onlineExecutor, nothingToDo4OfflineUser);
	}

	public void runIfOnlineOrOffline(Long userId, Function<Long, User> onlineUserGetter, Consumer<User> onlineExecutor, Consumer<Long> offlineExecutor) {
		Objects.requireNonNull(userId, "<UserService> userId can't be null while runOnlineOrOffline!");
		Objects.requireNonNull(onlineUserGetter, "<UserService> onlineUserGetter can't be null while runOnlineOrOffline!");
		Objects.requireNonNull(onlineExecutor, "<UserService> onlineExecutor can't be null while runOnlineOrOffline!");
		Objects.requireNonNull(offlineExecutor, "<UserService> offlineExecutor can't be null while runOnlineOrOffline!");
		User user = onlineUserGetter.apply(userId);
		if (user != null) {
			final ResultConst resultConst = UserSerialDispatch.post(userId, () -> {
				User user1 = onlineUserGetter.apply(userId);
				if (user1 != null) {
					onlineExecutor.accept(user1);
				} else {
					offlineExecutor.accept(userId);
				}
			});
			if (resultConst.isSuccess()) {
				return;
			}
			MainLogger.userLog.warn("<UserService> postJob2User failed user={} resultConst={}", userId, resultConst.getId());
			offlineExecutor.accept(userId);
			return;
		}
		offlineExecutor.accept(userId);
	}

	/**
	 * 给指定本地在线玩家投递任务，失败有返回值，要求玩家此刻在本进程
	 */
	public ResultConst runIfOnline(Long userId, Consumer<User> userConsumer) {
		return this.runIfOnline(userId, new SimpleCannotDropLocalUserJob(userConsumer));
	}

	/**
	 * 给指定本地在线玩家投递任务，失败有返回值，要求玩家此刻在本进程
	 */
	public ResultConst runIfOnline(Long userId, LocalUserJob localUserJob) {
		// 投递交给 UserSerialDispatch：首选「该用户自己的 Actor」（按 userId 串行、不同用户并行），
		// 投不出去才回落到会话 lane。见 UserSerialDispatch 的回落链说明。
		return UserSerialDispatch.post(userId, new LocalUserJob4User(userId, localUserJob));
	}

	// 2026-11-16 删掉三块外部引擎专属的入口（连同 userjob 一起退出）：
	//   runJobGlobal       —— 跨进程投递 SerializableRunnable（本模块零调用方）
	//   fakeUserGlobalLogin / fakeUserLocallyLogin —— 借一个假会话把任务跑起来（零调用方）
	// 要跨进程协调时按 RPC04 的 gRPC 有类型命令重做，不要在这里加回外部类型。

    public PackageStateConfig getPackageStateConfig(User user) {
        return getPackageStateConfig(() -> UserService.instance.getUserData(user));
    }

    public PackageStateConfig getPackageStateConfig(long userId) {
        return getPackageStateConfig(() -> UserService.instance.getUserData(userId));
    }

    //-------------private
    private PackageStateConfig getPackageStateConfig(Supplier<UserData> userDataSupplier) {
        int envId = getEnvId();
        String packageVersion = getPackageVersion();
        String packageId = userDataSupplier.get().getPackageId();
        return ConfigCaches.packageState().getPackageStateConfig(envId, packageId, packageVersion);
    }

    private static int getEnvId() {
        return ConfigCaches.common().getValueAsInt(CommonConfigKeys.DEFAULT_ENV_ID.getKey(), 1);
    }

    private static String getPackageVersion() {
        return ConfigCaches.common().getValueAsString(CommonConfigKeys.DEFAULT_PACKAGE_VERSION.getKey(), "1.0");
    }

	public int getTodayOnlineSeconds(User user) {
		return UserOnlineRecord.getUserOnlineRecord(user).getTodayOnlineSeconds();
	}

	public List<Long> getAllUserIds(int zoneRId) {
		ZoneUnitConfig zoneUnit = ZoneService.instance.getZoneUnitConfig(zoneRId);
		if (zoneUnit == null) {
			return Collections.emptyList();
		}
		// 分片列表与单人路由同源：UserShardCatalog.targetIdsOfUnit 内部就是
		// userDbAliasesOfUnit（含已并入本单元的老区），不再用 DbManager.getDb(alias) 自己拼。
		UserShardCatalog catalog = userCatalog();
		List<Long> resultList = new ArrayList<>();
		for (String targetId : catalog.targetIdsOfUnit(zoneRId)) {
			resultList.addAll(UserDAO.selectUserIds(catalog.databaseFor(targetId)));
		}
		return resultList;
	}

	public List<Long> getOfflineUserIds(){
		return UserManager.instance.getOfflineUserIds();
	}

	public int getTotalOnlineSeconds(User user) {
		return UserOnlineRecord.getUserOnlineRecord(user).getTotalOnlineSeconds();
	}

	/**
	 * 玩家库的默认路由（表 {@code UserData}）。
	 *
	 * <p>每次现建（很轻，只持有 Supplier）：路由表随拓扑热更整份替换，
	 * 缓存成静态字段会把热更后的新表挡在外面。
	 */
	private static UserShardCatalog userCatalog() {
		return ShardRouters.userCatalog(ZoneService.instance::getUserDbRouteTable, "userdata");
	}

}
