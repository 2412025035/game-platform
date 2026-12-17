package com.zyd.game.gameserver.user;

import com.zyd.game.base.util.Collects;
import com.zyd.game.base.util.Strings;
import com.zyd.game.gameserver.db.shard.ShardRouters;
import com.zyd.game.gameserver.db.shard.UserShardCatalog;
import com.zyd.game.gameserver.db.shard.UserShardRouter;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.jdbc.SqlExecutor;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class UserDAO {

	private static final String insertUserData = "INSERT INTO userdata(UserId,AccountId,ZoneId,RegisterTime)VALUES(?,?,?,NOW())";
	private static final String insertUserDataIgnore = "INSERT IGNORE INTO userdata(UserId,AccountId,ZoneId,RegisterTime)VALUES(?,?,?,NOW())";
	private static final String selectUserData = "SELECT * FROM userdata WHERE UserId=?";
	private static final String selectUserDatas = "SELECT * FROM userdata WHERE UserId in (%s)";
	private static final String selectRoleNames = "SELECT UserId, Nickname FROM majesty WHERE UserId in (%s)";
	private static final String updateUserData = "UPDATE userdata SET LatestLoginTime=?,LatestLogoutTime=?,LatestDeviceInfo=?,AddictionSeconds=?,IsAssistAccount=? WHERE UserId=?";
	private static final String selectAllUserIds = "SELECT UserId FROM userdata";
	private static final String selectLatestLoginUserIdsV1 = "SELECT UserId From userdata WHERE LatestLoginTime>=? and userId in (%s)";
    //获取不严格的在线用户
    private static final String selectOnLineUserWithNotStrict = "SELECT UserId From userdata Where LatestLogoutTime<=LatestLoginTime ";

    /** 某个玩家库里的「非严格在线用户」；{@code userDb} 由 {@code UserShardCatalog} 的某个目标给出。 */
    public static List<Long> selectOnLineUserWithNotStrict(SqlExecutor userDb) {
        return userDb.query(selectOnLineUserWithNotStrict, rs -> rs.getLong("UserId"));
    }
	public static void insertUserData(long userId, long accountId, int zoneId) {
		insertUserData(defaultCatalog(), userId, accountId, zoneId);
	}

	/** 分片版本：{@code userId} 决定落哪个库。 */
	public static void insertUserData(UserShardRouter router, long userId, long accountId, int zoneId) {
		router.databaseOf(userId).update(insertUserData, userId, accountId, zoneId);
	}

	/**
	 * 恢复 account2zone 已存在但 userdata 缺失的窗口；主键冲突时忽略，绝不覆盖已有角色。
	 * 调用方必须先确认 mapping 与 userId 前缀，并在插入前读取确认 userdata 不存在。
	 */
	public static void insertUserDataIgnore(UserShardRouter router, long userId, long accountId, int zoneId) {
		router.databaseOf(userId).update(insertUserDataIgnore, userId, accountId, zoneId);
	}

	public static UserData selectUserData(long userId) {
		return selectUserData(defaultCatalog(), userId);
	}

	/** 分片版本：{@code userId} 决定落哪个库。 */
	public static UserData selectUserData(UserShardRouter router, long userId) {
		return router.databaseOf(userId)
				.queryOne(selectUserData, rs -> UserData.builder.convert(rs), userId)
				.orElse(null);
	}

	public static List<UserData> selectUserDatas(List<Long> userIdList) {
		return selectUserDatas(defaultCatalog(), userIdList);
	}

	/**
	 * 分片版本：按目标分组后再查。
	 *
	 * <p>旧实现只取 {@code userIdList.get(0)} 的库 —— 列表跨分片时只会查到第一个分片，
	 * 结果静默偏小。这里按 {@code targetOf} 分组，每个分片一条 {@code IN} 查询。
	 */
	public static List<UserData> selectUserDatas(UserShardRouter router, List<Long> userIdList) {
		if (Collects.isEmpty(userIdList)) {
			return Collections.emptyList();
		}
		Map<String, List<Long>> byTarget = new LinkedHashMap<String, List<Long>>();
		for (Long userId : userIdList) {
			if (userId == null) {
				continue;
			}
			byTarget.computeIfAbsent(router.targetOf(userId), ignored -> new ArrayList<Long>()).add(userId);
		}
		List<UserData> result = new ArrayList<UserData>();
		for (Map.Entry<String, List<Long>> entry : byTarget.entrySet()) {
			String userIds = Strings.join(entry.getValue(), ",");
			String sql = String.format(selectUserDatas, userIds);
			result.addAll(router.databaseFor(entry.getKey())
					.query(sql, rs -> UserData.builder.convert(rs)));
		}
		return result;
	}

	/**
	 * 按 userId 分片批量读取角色名。majesty 与 userdata 同属玩家库，不能只查第一个分片。
	 * 返回 Map 而不是实体：登录角色列表只需要 Nickname，不应加载整份角色养成数据。
	 */
	public static Map<Long, String> selectRoleNames(UserShardRouter router, List<Long> userIdList) {
		if (Collects.isEmpty(userIdList)) {
			return Collections.emptyMap();
		}
		Map<String, List<Long>> byTarget = new LinkedHashMap<String, List<Long>>();
		for (Long userId : userIdList) {
			if (userId != null) {
				byTarget.computeIfAbsent(router.targetOf(userId), ignored -> new ArrayList<Long>()).add(userId);
			}
		}
		Map<Long, String> result = new LinkedHashMap<Long, String>();
		for (Map.Entry<String, List<Long>> entry : byTarget.entrySet()) {
			String userIds = Strings.join(entry.getValue(), ",");
			String sql = String.format(selectRoleNames, userIds);
			List<Map.Entry<Long, String>> names = router.databaseFor(entry.getKey()).query(sql,
					rs -> new java.util.AbstractMap.SimpleImmutableEntry<Long, String>(
							rs.getLong("UserId"), rs.getString("Nickname")));
			for (Map.Entry<Long, String> name : names) {
				result.put(name.getKey(), name.getValue());
			}
		}
		return result;
	}

	public static List<Long> selectUserIds(SqlExecutor userDb) {
		return userDb.query(selectAllUserIds, rs -> rs.getLong("UserId"));
	}

	public static void updateUserData(long userId, Date latestLoginTime, Date latestLogoutTime, String latestDeviceInfo, int addictionSeconds, boolean isAssistAccount) {
		updateUserData(defaultCatalog(), userId, latestLoginTime, latestLogoutTime, latestDeviceInfo,
				addictionSeconds, isAssistAccount);
	}

	/** 分片版本：{@code userId} 决定落哪个库。 */
	public static void updateUserData(UserShardRouter router, long userId, Date latestLoginTime,
			Date latestLogoutTime, String latestDeviceInfo, int addictionSeconds, boolean isAssistAccount) {
		router.databaseOf(userId).update(updateUserData, latestLoginTime, latestLogoutTime, latestDeviceInfo,
				addictionSeconds, isAssistAccount, userId);
	}

	private static final String updateUserDataIdCard = "UPDATE userdata SET IdCard=? WHERE UserId=?";

	public static void updateUserDate(long userId, String idCard) {
		updateUserDate(defaultCatalog(), userId, idCard);
	}

	/** 分片版本：{@code userId} 决定落哪个库。 */
	public static void updateUserDate(UserShardRouter router, long userId, String idCard) {
		router.databaseOf(userId).update(updateUserDataIdCard, idCard, userId);
	}

	/**
	 * 「最近登录」的用户；{@code userDb} 由路由按 {@code targetId} 给出。
	 *
	 * <p>全量扫描走 {@code UserShardCatalog} 的目标列表，而不是再用
	 * {@code DbGroup.getDbs()} 推导分片（那是第二套说法）。
	 */
	public static List<Long> selectLatestLoginUserIds(SqlExecutor userDb, long latestLoginTimeMsLimit,
			List<Long> userIds) {
		if (userIds.isEmpty()) {
			return Collections.emptyList();
		}
		String join = Strings.join(userIds, ",");
		String finalSql = String.format(selectLatestLoginUserIdsV1, join);
		return userDb.query(finalSql, rs -> rs.getLong("UserId"), new Timestamp(latestLoginTimeMsLimit));
	}

	/**
	 * 玩家主数据表（{@code UserData}）的路由。
	 *
	 * <p><b>为什么公开</b>：调用点显式传路由时，读代码的人能看到「这里换了一个库」；
	 * 用无参重载则路由藏在方法体里。每次现建（很轻，只持有 Supplier）：
	 * 路由表随拓扑热更整份替换，缓存成静态字段会把热更后的新表挡在外面。
	 */
	public static UserShardCatalog userDataCatalog() {
		return ShardRouters.userCatalog(ZoneService.instance::getUserDbRouteTable, "userdata");
	}

	/** 默认路由：没有显式传路由的老调用点用它（等价于 {@link #userDataCatalog()}）。 */
	private static UserShardCatalog defaultCatalog() {
		return userDataCatalog();
	}
}
