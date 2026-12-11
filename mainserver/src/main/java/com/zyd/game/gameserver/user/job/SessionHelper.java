package com.zyd.game.gameserver.user.job;

import com.zyd.game.gameserver.constant.RedisKeys;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserConst;
import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.misc.key.RedisNames;
import com.zyd.game.redis.RedisManager;
import com.zyd.game.redis.RedisNode;

import java.util.Map;

public class SessionHelper {

	/**
	 * 登录成功时登记用户位置（<b>与外部 {@code UserLocationHelper} 逐字节一致</b>）。
	 *
	 * <p><b>为什么格式必须是 {@code zoneUnitId_zoneId_hostPort}</b>：这是 Redis 里的既有数据，
	 * 其它进程（登录服 / GM / 跨服）按这个格式解析；改成 {@code zoneUnitId_zoneId}
	 * 会让它们读到的 hostPort 变成 {@code null}。所以这里不能"顺手简化"。
	 *
	 * <p><b>为什么同时写当前与上一次位置</b>：外部实现就是 mset 两个键（值相同），
	 * 登录判定会读 {@code sploc_} 那个键；只写一个会让换机/断线重连判定失效。
	 *
	 * <p><b>失败不吞</b>：外部实现的注释是「不能捕获！保存必须成功」—— 写不进去要让它抛，
	 * 由 {@code doRegisterLocal} 的外层 catch 转成登录失败并关会话，而不是让玩家"登录成功但位置丢失"。
	 */
	public static void registerUserLocation(long userId, int zoneUnitId, int zoneId, String userLocation) {
		String currentKey = RedisKeys.buildKey(RedisKeys.SessionNode.SESSION_LOCATION_KEY_PREFIX, userId);
		String preKey = RedisKeys.buildKey(RedisKeys.SessionNode.SESSION_PRE_LOCATION_KEY_PREFIX, userId);
		String data = String.format("%d_%d_%s", zoneUnitId, zoneId, userLocation);
		RedisManager.instance().getRedisNode(RedisNames.SESSION).mset(Map.of(currentKey, data, preKey, data));
	}

	public static void registerUserLocation(User user) {
		try {
			long userId = user.getId();
            String key = RedisKeys.buildKey(RedisKeys.SessionNode.SESSION_LOCATION_KEY_PREFIX, userId);
            String dataPattern = "%d_%d";
            String data = String.format(dataPattern, user.getZone().getZoneUnit().getZoneUnitId(), user.getZone().getZoneId());
            user.getZone().getRedisNode(RedisNames.SESSION).set(key, data);
		} catch (Throwable t) {
			MainLogger.defaultLog.error("<SessionHelper> register user location error! user={}", user, t);
		}
	}

	public static String getUserSessionId(Zone zone, long userId) {
        String key = RedisKeys.buildKey(RedisKeys.SessionNode.SESSION_ID_KEY_PREFIX, userId);
        return zone.getRedisNode(RedisNames.SESSION).get(key);
	}

	/**
	 * 按 token 查会话事实（{@code st_{token}}）。
	 *
	 * <p>登录网关签发 token 时写入，TTL 由 Redis 强制；过期或撤销后查不到即视为无效会话。
	 *
	 * @return 解析成功的事实；token 为空、键不存在或值格式非法时为空
	 */
	public static java.util.Optional<SessionTokenRecord> findSessionByToken(Zone zone, String token) {
		if (token == null || token.isBlank()) {
			return java.util.Optional.empty();
		}
		String key = RedisKeys.buildKey(RedisKeys.SessionNode.SESSION_TOKEN_KEY_PREFIX, token);
		return SessionTokenRecord.parse(zone.getRedisNode(RedisNames.SESSION).get(key));
	}
	
	public static void setUserRechargeInfo(User user,long orderId,int productId)
	{
        String key = RedisKeys.buildKey(RedisKeys.SessionNode.USER_RECHARGEINFO, user.getId());
        user.getZone().getRedisNode(RedisNames.SESSION).set(key, orderId + "," + productId);
	}
	
	public static void clearSession(User user) {
		try {
			long userId = user.getId();
			RedisNode redisNode = user.getZone().getRedisNode(RedisNames.SESSION);
			// 清除位置信息
            String sessionLocationKey = RedisKeys.buildKey(RedisKeys.SessionNode.SESSION_LOCATION_KEY_PREFIX, userId);
            redisNode.del(sessionLocationKey);
			// 会话键保留到自然过期：踢人/登出后玩家仍可能需要凭同一 token 重连，
			// 是否允许由登录判定（si_ 与 st_ 的一致性）决定，这里不提前删 token 索引。
            String sessionIdKey = RedisKeys.buildKey(RedisKeys.SessionNode.SESSION_ID_KEY_PREFIX, userId);
            redisNode.expire(sessionIdKey, (int) (UserConst.WEB_SESSION_OUTTIME / 1000L));
		} catch (Throwable t) {
			MainLogger.defaultLog.error("<SessionHelper> clear session error! user={}", user, t);
		}
	}
	
}
