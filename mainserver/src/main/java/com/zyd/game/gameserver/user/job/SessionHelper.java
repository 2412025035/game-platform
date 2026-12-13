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
			MainLogger.userLog.error("<SessionHelper> register user location error! user={}", user, t);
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
	
	/**
	 * 显式安全注销：删除当前 token 索引与 si_ 反向索引。
	 *
	 * <p>只在 {@code si_} 仍指向该 token 时删除 {@code st_}，避免迟到的踢人/登出删除用户刚轮换的新会话。
	 * Redis 异常向上抛给调用方的安全路径记录；普通断线仍走 {@link #clearSession(User)}，不能调用本方法。
	 */
	public static boolean revokeCurrentSession(User user) {
		return revokeStoredSession(user.getZone().getRedisNode(RedisNames.SESSION), user.getId());
	}

	/**
	 * 用户不在线时，也要撤销 Redis 中可能仍可用于重新登录的旧会话。
	 *
	 * <p>离线用户没有可提供 Redis 节点的在线 Zone，因此从进程级 {@link RedisManager} 取
	 * 所有游戏服共享的 {@code session} 节点。没有 {@code si_} 索引时无法定位孤立的 {@code st_}，
	 * 返回 {@code false} 只表示本次没有可条件删除的当前会话，不表示该用户曾经在线。
	 */
	public static boolean revokeStoredSession(long userId) {
		return revokeStoredSession(RedisManager.instance().getRedisNode(RedisNames.SESSION), userId);
	}

	/** 可注入 Redis 节点的撤销实现；仅当 {@code si_} 仍指向读到的 token 时删除两键。 */
	public static boolean revokeStoredSession(RedisNode redisNode, long userId) {
		if (userId <= 0) {
			throw new IllegalArgumentException("userId 必须为正：" + userId);
		}
		String sessionIdKey = RedisKeys.buildKey(RedisKeys.SessionNode.SESSION_ID_KEY_PREFIX, userId);
		String token = redisNode.get(sessionIdKey);
		if (token == null || token.isBlank()) {
			return false;
		}
		String tokenKey = RedisKeys.buildKey(RedisKeys.SessionNode.SESSION_TOKEN_KEY_PREFIX, token);
		return revokeIfCurrent(redisNode, sessionIdKey, tokenKey, token);
	}

	/** 条件撤销的共享入口；脚本语义：仅当 si_ == token 时删 st_ 与 si_。 */
	public static boolean revokeIfCurrent(RedisNode redisNode, String sessionIdKey, String tokenKey, String token) {
		return redisNode.compareAndDeleteBoth(sessionIdKey, tokenKey, token);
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
			MainLogger.userLog.error("<SessionHelper> clear session error! user={}", user, t);
		}
	}
	
}
