package com.zyd.game.gameserver.user;

import com.zyd.game.base.util.Strings;
import com.zyd.game.gameserver.counter.Counter;
import com.zyd.game.gameserver.counter.CounterProvider;
import com.zyd.game.gameserver.db.DbNames;
import com.zyd.game.gameserver.db.runtime.ResultSetConvertor;
import com.zyd.game.gameserver.db.shard.ShardRouter;
import com.zyd.game.gameserver.db.shard.ShardRouters;
import com.zyd.game.misc.consts.AddictionConst;
import com.zyd.game.misc.key.CounterKeys;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Date;
import java.util.List;

public class AccountDAO {

	public static final String SELECT_ACCOUNT = "SELECT * FROM account WHERE AccountId = ?;";
	private static final String INSERT_ACCOUNT_DATA = "INSERT IGNORE INTO accountdata(AccountId,RegisterTime)VALUES(?,NOW())";
	private static final String INSERT_ACCOUNT =
			"INSERT IGNORE INTO account(AccountId,PackageId,LoginType,ChannelId,ThirdAccount,ThirdUserName,ActiveTime)"
					+ " VALUES(?,?,?,?,?,?,NOW())";
	private static final String UPDATE_ACCOUNT_DATA = "UPDATE accountdata SET LatestLoginTime=?,LatestLogoutTime=? WHERE AccountId=?";
	private static final String SELECT_ACCOUNT2ZONE = "SELECT ZoneId, UserId FROM account2zone WHERE AccountId=? AND ZoneId IN (#ZoneId#) ORDER BY ZoneId ASC";
	private static final String SELECT_ALL_ACCOUNT2ZONE = "SELECT ZoneId, UserId FROM account2zone WHERE AccountId=? ORDER BY ZoneId ASC, UserId ASC";
	private static final String INSERT_ACCOUNT2ZONE = "INSERT INTO account2zone(AccountId,ZoneId,UserId)VALUES(?,?,?)";
	private static final String KEY_ACCOUNT_LOGIN = "kal";

	public static Account selectAccount(long accountId) {
		return selectAccount(accountRouter("account"), accountId);
	}

	/** 分片版本：{@code accountId} 决定落哪个库。 */
	public static Account selectAccount(ShardRouter router, long accountId) {
		return router.databaseOf(accountId)
				.queryOne(SELECT_ACCOUNT, rs -> Account.builder.convert(rs), accountId)
				.orElse(null);
	}

	public static long incAccountLogin(long accountId){
		final Counter counter = CounterProvider.instance().getAccountDbCounter();
		final String key = CounterKeys.USER_FIRST_LOGIN.buildKey(KEY_ACCOUNT_LOGIN);
		return counter.incr(accountId, key, 1);
	}

	public static void insertAccountData(long accountId) {
		insertAccountData(accountRouter("accountdata"), accountId);
	}

	/**
	 * 写账号主数据行（幂等：{@code INSERT IGNORE}，主键是 accountId）。
	 *
	 * <p>分片规则：{@code accountId} 决定落哪个库。
	 */
	public static void insertAccount(ShardRouter router, long accountId, String packageId, int loginType,
			int channelId, String thirdAccount, String thirdUserName) {
		router.databaseOf(accountId).update(INSERT_ACCOUNT, accountId, packageId, loginType, channelId,
				thirdAccount, thirdUserName);
	}

	/** 分片版本：{@code accountId} 决定落哪个库。 */
	public static void insertAccountData(ShardRouter router, long accountId) {
		router.databaseOf(accountId).update(INSERT_ACCOUNT_DATA, accountId);
	}

	public static void updateAccountData(long accountId, Date latestLoginTime, Date latestLogoutTime) {
		updateAccountData(accountRouter("accountdata"), accountId, latestLoginTime, latestLogoutTime);
	}

	/** 分片版本：{@code accountId} 决定落哪个库。 */
	public static void updateAccountData(ShardRouter router, long accountId, Date latestLoginTime,
			Date latestLogoutTime) {
		router.databaseOf(accountId).update(UPDATE_ACCOUNT_DATA, latestLoginTime, latestLogoutTime, accountId);
	}

	public static List<ZoneIdUserId> selectZoneIdUserIdByAccountZone(long accountId, List<Integer> zoneIdList) {
		return selectZoneIdUserIdByAccountZone(accountRouter("account2zone"), accountId, zoneIdList);
	}

	/** 分片版本：{@code accountId} 决定落哪个库。 */
	public static List<ZoneIdUserId> selectZoneIdUserIdByAccountZone(ShardRouter router, long accountId,
			List<Integer> zoneIdList) {
		String sql = SELECT_ACCOUNT2ZONE.replace("#ZoneId#", Strings.join(zoneIdList, ","));
		return router.databaseOf(accountId)
				.query(sql, rs -> ZoneIdUserId.convertor.convert(rs), accountId);
	}

	/** 查询账号在所有原始区服下的 mapping；角色列表不能先按当前区服过滤，否则会漏掉合服前角色。 */
	public static List<ZoneIdUserId> selectAllZoneIdUserIdByAccount(long accountId) {
		return selectAllZoneIdUserIdByAccount(accountRouter("account2zone"), accountId);
	}

	public static List<ZoneIdUserId> selectAllZoneIdUserIdByAccount(ShardRouter router, long accountId) {
		return router.databaseOf(accountId)
				.query(SELECT_ALL_ACCOUNT2ZONE, rs -> ZoneIdUserId.convertor.convert(rs), accountId);
	}

	public static void insertAccount2Zone(long accountId, int zoneId, long userId) {
		insertAccount2Zone(accountRouter("account2zone"), accountId, zoneId, userId);
	}

	/** 分片版本：{@code accountId} 决定落哪个库。 */
	public static void insertAccount2Zone(ShardRouter router, long accountId, int zoneId, long userId) {
		router.databaseOf(accountId).update(INSERT_ACCOUNT2ZONE, accountId, zoneId, userId);
	}

	public static final String REPLACE_ID_CARD = "REPLACE INTO accountidcard(AccountId,Name,IdCard) VALUES(?,AES_ENCRYPT(?,?),?)";

	public static void insertIdCard(long accountId, String name, String idCard) {
		insertIdCard(accountRouter("accountidcard"), accountId, name, idCard);
	}

	/** 分片版本：{@code accountId} 决定落哪个库。 */
	public static void insertIdCard(ShardRouter router, long accountId, String name, String idCard) {
		router.databaseOf(accountId).update(REPLACE_ID_CARD, accountId, name,
				AddictionConst.NAME_ENCRYPT_KEY, idCard);
	}

	private static final String SELECT_ID_CARD = "SELECT IdCard From accountidcard WHERE AccountId=?";

	public static String selectIdCard(long accountId) {
		return selectIdCard(accountRouter("accountidcard"), accountId);
	}

	/** 分片版本：{@code accountId} 决定落哪个库。 */
	public static String selectIdCard(ShardRouter router, long accountId) {
		return router.databaseOf(accountId)
				.queryOne(SELECT_ID_CARD, rs -> ResultSetConvertor.STRING.convert(rs), accountId)
				.orElse(null);
	}

	private static final String SELECT_FACILITY_ID = "SELECT FacilityId FROM account WHERE AccountId=?";

	public static String selectFacilityId(long accountId) {
		return selectFacilityId(accountRouter("account"), accountId);
	}

	/** 分片版本：{@code accountId} 决定落哪个库。 */
	public static String selectFacilityId(ShardRouter router, long accountId) {
		return router.databaseOf(accountId)
				.queryOne(SELECT_FACILITY_ID, rs -> ResultSetConvertor.STRING.convert(rs), accountId)
				.orElse(null);
	}

	/**
	 * 账号主数据表（{@code Account}）的路由。
	 *
	 * <p><b>为什么公开</b>：调用点显式传路由时，读代码的人能看到「这里换了一个库」。
	 * 账号表仍由库组算法选库，与改造前一致。
	 */
	public static ShardRouter router() {
		return accountRouter("account");
	}

	/**
	 * 默认路由：没有显式传路由的老调用点用它。
	 *
	 * <p>每次现建（只持有库组与函数）：库组来自 {@code DbManager}，
	 * 账号表仍由库组的算法选库，与改造前一致。装配细节见 {@link ShardRouters}。
	 */
	private static ShardRouter accountRouter(String tableName) {
		return ShardRouters.dbGroupRouter(DbNames.ACCOUNT, tableName);
	}

	public static class ZoneIdUserId {
		public final int zoneId;
		public final long userId;
		
		static final ResultSetConvertor<ZoneIdUserId> convertor = new ResultSetConvertor<AccountDAO.ZoneIdUserId>() {
			@Override
			public ZoneIdUserId convert(ResultSet rs) throws SQLException {
				int zoneId = rs.getInt("ZoneId");
				long userId = rs.getLong("UserId");
				return new ZoneIdUserId(zoneId, userId);
			}
		};
		
		public ZoneIdUserId(int zoneId, long userId) {
			super();
			this.zoneId = zoneId;
			this.userId = userId;
		}
		
	}
}
