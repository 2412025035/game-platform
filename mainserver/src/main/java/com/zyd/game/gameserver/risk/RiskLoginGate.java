package com.zyd.game.gameserver.risk;

import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.misc.key.RedisNames;
import com.zyd.game.redis.RedisNode;
import com.zyd.game.risk.RiskDenyKeys;
import com.zyd.game.risk.RiskLevel;

/**
 * <b>登录时的风控准入</b>：进入游戏服的会话是否已被拒绝或封禁。
 *
 * <h2>查什么</h2>
 * <ul>
 *   <li>{@code rs:deny:u:<userId>} / {@code rs:deny:i:<ip>}：GM 审核台下发的拒绝镜像；</li>
 *   <li>{@link RiskRuntime#levelOf(long)} 达到 {@link RiskLevel#L6_BAN}：决策面快照的封禁档。</li>
 * </ul>
 * 账号维度（{@code a}）在登录网关已经查过（签发票据之前），这里不重复查：
 * 游戏服拿不到账号 id 而不查库（{@code SessionTokenRecord} 里有，但它的契约只承诺给登录流程用）。
 *
 * <h2>失败方向：放行并记 WARN</h2>
 * 与登录网关相反（那边读失败要求验证），这里 Redis 故障时<b>放行</b>：
 * 票据本身已经由网关严格校验过，游戏服是「进来之后」的第二道，且没有下发验证的能力；
 * 让所有人在风控存储故障时登不进游戏，是把风控故障放大成停服。
 * 真正的应急处置由 {@link RiskKickJob} 在存储恢复后补踢。
 *
 * <p><b>并发</b>：无状态；{@link RedisNode} 线程安全。
 */
public final class RiskLoginGate {

    private RiskLoginGate() {
    }

    /**
     * 该会话是否应被拒绝登录。
     *
     * @param zone   目标区服（可空：空时只查内存档位）
     * @param userId 玩家 id
     * @param ip     来源 IP（可空）
     * @return {@code true} = 拒绝（调用方回 {@code CAN_NOT_LOGIN}）
     */
    public static boolean denied(Zone zone, long userId, String ip) {
        RedisNode redis;
        try {
            redis = zone == null ? null : zone.getRedisNode(RedisNames.SESSION);
        } catch (RuntimeException e) {
            MainLogger.userLog.warn("<RiskLoginGate> 取会话 Redis 失败，按无存储处理。userId={}", userId, e);
            redis = null;
        }
        return denied(redis, userId, ip);
    }

    /**
     * 同上，直接用会话 Redis（{@code null} = 只查内存档位）。
     *
     * <p>单独开这个重载是为了让用例不必构造整个 {@link Zone}。
     */
    public static boolean denied(RedisNode redis, long userId, String ip) {
        try {
            if (userId > 0 && RiskRuntime.levelOf(userId).ordinal() >= RiskLevel.L6_BAN.ordinal()) {
                return true;
            }
            if (redis == null) {
                return false;
            }
            if (userId > 0 && active(redis, "u", Long.toString(userId))) {
                return true;
            }
            return ip != null && !ip.isBlank() && active(redis, "i", ip.trim());
        } catch (RuntimeException e) {
            MainLogger.userLog.warn("<RiskLoginGate> 风控准入读取失败，放行（网关已严格准入）。userId={} ip={}",
                    userId, ip, e);
            return false;
        }
    }

    private static boolean active(RedisNode redis, String type, String id) {
        String raw = redis.get(RiskDenyKeys.key(type, id));
        if (raw == null) {
            return false;
        }
        try {
            return Long.parseLong(raw.trim()) > System.currentTimeMillis();
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
