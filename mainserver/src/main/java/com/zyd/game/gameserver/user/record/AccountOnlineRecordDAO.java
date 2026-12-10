package com.zyd.game.gameserver.user.record;

import com.zyd.game.gameserver.db.shard.ShardRouter;
import com.zyd.game.gameserver.db.shard.ShardRouters;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.user.record.UserOnlineRecordDAO.OnlineRecord;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class AccountOnlineRecordDAO {

	private static final String INSERT_OR_UPDATE_ONLINE_SECONDS = "INSERT INTO `accountonlinerecord`(`AccountId`,`Date`,`UserId`,`OnlineSeconds`,`LoginCount`) VALUES(?,?,?,?,0) ON DUPLICATE KEY UPDATE `OnlineSeconds`=VALUES(`OnlineSeconds`)";
	private static final String INCREASE_LOGIN_COUNT = "INSERT INTO `accountonlinerecord`(`AccountId`,`Date`,`UserId`,`OnlineSeconds`,`LoginCount`) VALUES(?,?,?,0,1) ON DUPLICATE KEY UPDATE `LoginCount`=`LoginCount`+1";

	public static void insertOrUpdateOnlineSeconds(long accountId, long userId, List<OnlineRecord> recordList) {
		insertOrUpdateOnlineSeconds(defaultRouter(), accountId, userId, recordList);
	}

	/** 分片版本：{@code accountId} 决定落哪个库。 */
	public static void insertOrUpdateOnlineSeconds(ShardRouter router, long accountId, long userId,
			List<OnlineRecord> recordList) {
		try {
			if (recordList == null || recordList.isEmpty()) {
				return;
			}
			Long _accountId = accountId;// 减少装箱
			Long _userId = userId;// 减少装箱
			List<Object[]> paramsList = new ArrayList<>(recordList.size());
			for (OnlineRecord record : recordList) {
				paramsList.add(new Object[] { _accountId, record.date, _userId, record.onlineSeconds });
			}
			router.databaseOf(accountId).batch(INSERT_OR_UPDATE_ONLINE_SECONDS, paramsList);
		} catch (Throwable t) {
			MainLogger.defaultLog.error("<AccountOnlineRecordDAO> insertOrUpdateOnlineSeconds error! accountId={} userId={}", accountId, userId, t);
		}
	}

	public static void increaseLoginCount(long accountId, long userId, Date date) {
		increaseLoginCount(defaultRouter(), accountId, userId, date);
	}

	/** 分片版本：{@code accountId} 决定落哪个库。 */
	public static void increaseLoginCount(ShardRouter router, long accountId, long userId, Date date) {
		try {
			router.databaseOf(accountId).update(INCREASE_LOGIN_COUNT, accountId, date, userId);
		} catch (Throwable t) {
			MainLogger.defaultLog.error("<AccountOnlineRecordDAO> increaseLoginCount error! accountId={} userId={} date={}", accountId, userId, date, t);
		}
	}

	public static void increaseLoginCount(List<Long[]> accountIdAndUserIdList, Date date) {
		increaseLoginCount(defaultRouter(), accountIdAndUserIdList, date);
	}

	/** 分片版本：按目标分组后每个分片一次批量写。 */
	public static void increaseLoginCount(ShardRouter router, List<Long[]> accountIdAndUserIdList, Date date) {
		try {
			if (accountIdAndUserIdList == null || accountIdAndUserIdList.isEmpty()) {
				return;
			}
			Map<String, List<Object[]>> paramsByTarget = new LinkedHashMap<>();
			for (Long[] accountIdAndUserId : accountIdAndUserIdList) {
				Long accountId = accountIdAndUserId[0];
				Long userId = accountIdAndUserId[1];
				paramsByTarget.computeIfAbsent(router.targetOf(accountId), ignored -> new ArrayList<>())
						.add(new Object[] { accountId, date, userId });
			}
			for (Map.Entry<String, List<Object[]>> e : paramsByTarget.entrySet()) {
				router.databaseFor(e.getKey()).batch(INCREASE_LOGIN_COUNT, e.getValue());
			}
		} catch (Throwable t) {
			MainLogger.defaultLog.error("<AccountOnlineRecordDAO> increaseLoginCount error! accountIdAndUserIdList={} date={} ", accountIdAndUserIdList, date,
					t);
		}
	}

	/** 默认路由：账号表仍由库组算法选库，表名 {@code AccountOnlineRecord}。 */
	private static ShardRouter defaultRouter() {
		return ShardRouters.accountRouter("accountonlinerecord");
	}
}
