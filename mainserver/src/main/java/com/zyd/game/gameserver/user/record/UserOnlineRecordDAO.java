package com.zyd.game.gameserver.user.record;

import com.zyd.game.gameserver.counter.Counter;
import com.zyd.game.gameserver.counter.CounterProvider;
import com.zyd.game.gameserver.db.shard.ShardRouters;
import com.zyd.game.gameserver.db.shard.UserShardRouter;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.misc.key.CounterKeys;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class UserOnlineRecordDAO {

	private static final String SELECT_USER_ONLINE_SECONDS = "SELECT `OnlineSeconds` FROM `UserOnlineRecord` WHERE `UserId`=? AND `Date`=?";
	private static final String SELECT_USER_LAST_ONLINE_DATE = "SELECT `Date` FROM `UserOnlineRecord` WHERE `UserId`=? AND `Date` < ? ORDER BY `DATE` DESC LIMIT 1";
	private static final String INSERT_OR_UPDATE_USER_ONLINE_RECORD = "INSERT INTO `UserOnlineRecord`(`UserId`,`Date`,`OnlineSeconds`) VALUES(?,?,?) ON DUPLICATE KEY UPDATE `OnlineSeconds`=VALUES(`OnlineSeconds`)";
	private static final String INCREASE_LOGIN_COUNT = "INSERT INTO `UserOnlineRecord`(`UserId`,`Date`,`OnlineSeconds`,`LoginCount`,`ArmyId`) VALUES(?,?,0,1,?) ON DUPLICATE KEY UPDATE `LoginCount`=`LoginCount`+1";

	private static final String USER_TOTAL_ONLINE_SECONDS = "tos";

	public static int selectUserOnlineSeconds(long userId, Date date) {
		return selectUserOnlineSeconds(defaultRouter(), userId, date);
	}

	/** 分片版本：{@code userId} 决定落哪个库。 */
	public static int selectUserOnlineSeconds(UserShardRouter router, long userId, Date date) {
		return router.databaseOf(userId)
				.queryOne(SELECT_USER_ONLINE_SECONDS, rs -> rs.getInt("OnlineSeconds"), userId, date)
				.orElse(0);
	}

	public static Date selectUserLastOnlineDate(long userId, Date date) {
		return selectUserLastOnlineDate(defaultRouter(), userId, date);
	}

	/** 分片版本：{@code userId} 决定落哪个库。 */
	public static Date selectUserLastOnlineDate(UserShardRouter router, long userId, Date date) {
		return router.databaseOf(userId)
				.queryOne(SELECT_USER_LAST_ONLINE_DATE, rs -> rs.getTimestamp("Date"), userId, date)
				.orElse(null);
	}

	public static void insertOrUpdateUserOnlineRecord(long userId, Date date, int onlineSeconds) {
		insertOrUpdateUserOnlineRecord(defaultRouter(), userId, date, onlineSeconds);
	}

	/** 分片版本：{@code userId} 决定落哪个库。 */
	public static void insertOrUpdateUserOnlineRecord(UserShardRouter router, long userId, Date date,
			int onlineSeconds) {
		router.databaseOf(userId).update(INSERT_OR_UPDATE_USER_ONLINE_RECORD, userId, date, onlineSeconds);
	}

	public static void insertOrUpdateUserOnlineRecord(long userId, List<OnlineRecord> recordList) {
		insertOrUpdateUserOnlineRecord(defaultRouter(), userId, recordList);
	}

	/** 分片版本：{@code userId} 决定落哪个库。 */
	public static void insertOrUpdateUserOnlineRecord(UserShardRouter router, long userId,
			List<OnlineRecord> recordList) {
		if (recordList == null || recordList.isEmpty()) {
			return;
		}
		List<Object[]> paramsList = new ArrayList<>(recordList.size());
		Long _userId = userId;
		for (OnlineRecord record : recordList) {
			paramsList.add(new Object[] { _userId, record.date, record.onlineSeconds });
		}
		router.databaseOf(userId).batch(INSERT_OR_UPDATE_USER_ONLINE_RECORD, paramsList);
	}

	public static void increaseLoginCount(long userId, Date date, long armyId) {
		increaseLoginCount(defaultRouter(), userId, date, armyId);
	}

	/** 分片版本：{@code userId} 决定落哪个库。 */
	public static void increaseLoginCount(UserShardRouter router, long userId, Date date, long armyId) {
		try {
			router.databaseOf(userId).update(INCREASE_LOGIN_COUNT, userId, date, armyId);
		} catch (Throwable t) {
			MainLogger.defaultLog.error("<UserOnlineRecordDAO> increaseLoginCount error!", t);
		}
	}

	public static void increaseLoginCount(List<Long> userIdList, Date date) {
		increaseLoginCount(defaultRouter(), userIdList, date);
	}

	/** 分片版本：按目标分组后每个分片一次批量写。 */
	public static void increaseLoginCount(UserShardRouter router, List<Long> userIdList, Date date) {
		try {
			Map<String, List<Object[]>> paramsByTarget = new LinkedHashMap<>();
			for (Long userId : userIdList) {
				// 业务接入点：军团 id 由玩法层的军团系统提供，迁入基础架构时移除，记 0。
				long armyId = 0L;
				paramsByTarget.computeIfAbsent(router.targetOf(userId), ignored -> new ArrayList<>())
						.add(new Object[] { userId, date, armyId });
			}
			for (Map.Entry<String, List<Object[]>> e : paramsByTarget.entrySet()) {
				router.databaseFor(e.getKey()).batch(INCREASE_LOGIN_COUNT, e.getValue());
			}
		} catch (Throwable t) {
			MainLogger.defaultLog.error("<UserOnlineRecordDAO> increaseLoginCount error!", t);
		}
	}

	/** 默认路由：与玩家主数据同源（{@code UserDbRouteTable}），表名 {@code UserOnlineRecord}。 */
	private static UserShardRouter defaultRouter() {
		return ShardRouters.userCatalog(ZoneService.instance::getUserDbRouteTable, "UserOnlineRecord");
	}

	public static int getUserTotalOnlineSeconds(long userId) {
		Counter userDbCounter = CounterProvider.instance().getUserDbCounter();
		return userDbCounter.getInt(userId, CounterKeys.USER_TOTAL_ONLINE_SECONDS.buildKey(USER_TOTAL_ONLINE_SECONDS));
	}

	public static void setUserTotalOnlineSeconds(long userId, int onlineSeconds) {
		Counter userDbCounter = CounterProvider.instance().getUserDbCounter();
		userDbCounter.set(userId, CounterKeys.USER_TOTAL_ONLINE_SECONDS.buildKey(USER_TOTAL_ONLINE_SECONDS), onlineSeconds);
	}

	public static class OnlineRecord {
		public final Date date;
		public final int onlineSeconds;

		public OnlineRecord(Date date, int onlineSeconds) {
			super();
			this.date = date;
			this.onlineSeconds = onlineSeconds;
		}
	}
}
