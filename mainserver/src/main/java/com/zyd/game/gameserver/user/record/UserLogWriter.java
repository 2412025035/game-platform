package com.zyd.game.gameserver.user.record;

import com.zyd.game.gameserver.constant.DbAsynWriterNames;
import com.zyd.game.gameserver.db.DbNames;
import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.DbManager;
import com.zyd.game.gameserver.log.DateSqlSupplier;
import com.zyd.game.gameserver.log.DbAsynWriterManager;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.log.ShardingDbTableWriter;
import com.zyd.game.gameserver.user.User;

import java.util.HashMap;
import java.util.Map;

public class UserLogWriter {

	private static final long PERIOD_MS = 20 * 1000L;// 每20秒触发回写
	private static final int SIZE_TRIGGER_FLUSH = 500;// 每500条触发回写
	private static final String EXECUTE_SQL = "INSERT INTO `${TableName}`(`UserId`,`ZoneId`,`IP`,`LogTime`,`OpType`,`OpContent`)VALUES(?,?,?,?,?,?)";
    private static final String CREATE_TABLE_SQL = "CREATE TABLE IF NOT EXISTS `${TableName}`(`UserId` bigint(20) unsigned NOT NULL,`ZoneId` int(10) unsigned NOT NULL,`IP` varchar(15) NOT NULL,`LogTime` datetime NOT NULL,`OpType` int(10) NOT NULL,`OpContent` varchar(1000) NOT NULL,KEY `Index_UserId`(`UserId`))ENGINE=InnoDB DEFAULT CHARSET=utf8mb4";
	private static final ShardingDbTableWriter writer = DbAsynWriterManager.instance.addDbAsynWriter(new ShardingDbTableWriter(DbAsynWriterNames.USER_LOG,
			PERIOD_MS, SIZE_TRIGGER_FLUSH, UserLogWriter::resolveDb,
			new DateSqlSupplier(EXECUTE_SQL, "TableName", "UserMonitorLogs%s"), new DateSqlSupplier(CREATE_TABLE_SQL, "TableName", "UserMonitorLogs%s")));

	/**
	 * 玩家日志按 {@code userId} 选库。
	 *
	 * <p><b>为什么不用 {@code UserDbRouteTable}</b>：日志在<b>独立库组</b>
	 * （{@link DbNames#USER_LOG}），它的库命名与分片规则和玩家资产库（{@code user_z*}）不是一回事；
	 * 把日志塞进资产库路由会让「日志库没配」变成「玩家数据读不到」。
	 *
	 * <p><b>为什么在这里打目标</b>：{@code ShardingDbTableWriter} 按 {@code Db} 缓冲、批量刷，
	 * 刷的那一刻已经拿不到「是谁写的」。路由点（{@code addParams}）是唯一能说清
	 * 「这条日志去了哪个库、哪张表」的地方，所以这里留一条 DEBUG。
	 *
	 * @throws IllegalStateException 库组选不出库（分片键合法但库没登记）
	 */
	private static Db resolveDb(Object dbShardingObject) {
		Db db = DbManager.getInstance().getDbGroup(DbNames.USER_LOG).getDb(dbShardingObject);
		if (db == null) {
			throw new IllegalStateException("<UserLogWriter> 日志库组没有对应的库：group=" + DbNames.USER_LOG
					+ " 分片键=" + dbShardingObject + "（分片键合法但库没登记，不要靠重试绕过）");
		}
		if (MainLogger.defaultLog.isDebugEnabled()) {
			MainLogger.defaultLog.debug("<shard userlog {}> 玩家日志", db.getName());
		}
		return db;
	}

    private static void logging(User user, UserMonitorLogBean[] beans) {
        if (beans == null || beans.length == 0) return;
        for (UserMonitorLogBean bean : beans) {
            writer.addParams(user.getIdKey(), bean.logTime, new Object[]{bean.userId, bean.zoneId,
                    bean.ip, bean.logTime, bean.typeId, bean.content});
        }
    }

	public static void logUserLogin(User user, boolean reconnect, String clientVersion, String deviceInfo, String os) {
		try {
            Map<String, String> paramMap = new HashMap<>(4);
            paramMap.put(UserMonitorHandle_Login.RECONNECT_KEY, String.valueOf(reconnect));
            paramMap.put(UserMonitorHandle_Login.CLIENT_VERSION_KEY, clientVersion);
            paramMap.put(UserMonitorHandle_Login.DEVICE_INFO_KEY, deviceInfo);
            paramMap.put(UserMonitorHandle_Login.OS_KEY, os);
            UserMonitorLogBean[] beans = UserMonitorLogType.LOGIN.monitorHandle.handle(user, paramMap);
            logging(user, beans);
		} catch (Throwable t) {
			MainLogger.defaultLog.error("<UserLogWriter> log user login error! userId={}", user.getIdKey(), t);
		}
	}

	public static void logUserLogout(User user, String reason) {
		try {
            Map<String, String> paramMap = new HashMap<>(1);
            paramMap.put(UserMonitorHandle_Logout.REASON_KEY, reason);
            UserMonitorLogBean[] beans = UserMonitorLogType.LOGIN_OUT.monitorHandle.handle(user, paramMap);
            logging(user, beans);
		} catch (Throwable t) {
			MainLogger.defaultLog.error("<UserLogWriter> log user logout error! userId={}", user.getIdKey(), t);
		}
	}

}
