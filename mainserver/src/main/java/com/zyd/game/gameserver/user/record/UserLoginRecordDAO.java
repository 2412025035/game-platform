package com.zyd.game.gameserver.user.record;

import com.zyd.game.gameserver.db.runtime.ResultSetConvertor;
import com.zyd.game.gameserver.db.shard.ShardRouters;
import com.zyd.game.gameserver.db.shard.UserShardRouter;
import com.zyd.game.gameserver.zone.ZoneService;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

public class UserLoginRecordDAO {

	private static final String SELECT_USER_LOGIN_RECORD = "SELECT `LoginIndex`,`LoginRecord` FROM `userloginrecord` WHERE `UserId`=?";
	private static final String INSERT_OR_UPDATE_USER_LOGIN_RECORD = "INSERT INTO `userloginrecord`(`UserId`,`LoginIndex`,`LoginRecord`) VALUES(?,?,?) ON DUPLICATE KEY UPDATE `LoginRecord`=CAST(`LoginRecord`|VALUES(`LoginRecord`) AS SIGNED)";

	public static List<UserLoginRecordBean> selectUserLoginRecord(long userId) {
		return selectUserLoginRecord(defaultRouter(), userId);
	}

	/** 分片版本：{@code userId} 决定落哪个库。 */
	public static List<UserLoginRecordBean> selectUserLoginRecord(UserShardRouter router, long userId) {
		return router.databaseOf(userId)
				.query(SELECT_USER_LOGIN_RECORD, rs -> UserLoginRecordBean.convertor.convert(rs), userId);
	}

	public static void insertOrUpdateUserLoginRecord(long userId, int loginIndex, long loginRecord) {
		insertOrUpdateUserLoginRecord(defaultRouter(), userId, loginIndex, loginRecord);
	}

	/** 分片版本：{@code userId} 决定落哪个库。 */
	public static void insertOrUpdateUserLoginRecord(UserShardRouter router, long userId, int loginIndex,
			long loginRecord) {
		router.databaseOf(userId).update(INSERT_OR_UPDATE_USER_LOGIN_RECORD, userId, loginIndex, loginRecord);
	}

	/** 默认路由：与玩家主数据同源（{@code UserDbRouteTable}），表名 {@code UserLoginRecord}。 */
	private static UserShardRouter defaultRouter() {
		return ShardRouters.userCatalog(ZoneService.instance::getUserDbRouteTable, "userloginrecord");
	}

	public static class UserLoginRecordBean {

		static final ResultSetConvertor<UserLoginRecordBean> convertor = new ResultSetConvertor<UserLoginRecordBean>() {
			@Override
			public UserLoginRecordBean convert(ResultSet rs) throws SQLException {
				int loginIndex = rs.getInt("LoginIndex");
				long loginRecord = rs.getLong("LoginRecord");
				return new UserLoginRecordBean(loginIndex, loginRecord);
			}
		};

		public final int loginIndex;
		public final long loginRecord;

		public UserLoginRecordBean(int loginIndex, long loginRecord) {
			super();
			this.loginIndex = loginIndex;
			this.loginRecord = loginRecord;
		}

	}
}
