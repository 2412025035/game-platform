package com.zyd.game.gameserver.risk;

import java.util.List;
import java.util.concurrent.TimeUnit;

import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.peer.UserCallDispatcher;
import com.zyd.game.gameserver.peer.UserCallRuntime;
import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleType;
import com.zyd.game.gameserver.scheduler.SchedulerManager;
import com.zyd.game.gameserver.user.UserConst;
import com.zyd.game.gameserver.user.UserService;
import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.misc.key.RedisNames;
import com.zyd.game.redis.RedisNode;
import com.zyd.game.risk.RiskDenyKeys;
import com.zyd.game.risk.RiskLevel;

/**
 * <b>封禁生效：把在线会话踢掉</b>（执行面闭环的最后一环）。
 *
 * <h2>为什么需要它</h2>
 * 登录准入只能挡住「下一次登录」。决策面把某账号升到 L6 或 GM 下发登录拒绝时，
 * 已经在线的人不会自己下线 —— 本任务周期性地把「在线且已被拒绝/封禁」的玩家踢掉。
 *
 * <h2>为什么踢人走 {@link UserCallDispatcher}</h2>
 * 玩家可能在本进程，也可能在别的游戏服节点：{@code kickOut} 本地优先、再问对端，
 * 并且会撤销登录 token（{@code kickOutUser4Amdin}），所以被踢的人不能立刻用旧 token 重连。
 *
 * <h2>失败与幂等</h2>
 * 单次读取失败只记 WARN，下一轮再试；踢人用确定性的 {@code requestId}（按玩家 + 截止时刻），
 * 同一轮重试不会重复执行，接收方去重表兜底。
 *
 * <p><b>并发</b>：运行在调度线程；只读 {@link RiskRuntime} 与 Redis。
 */
public final class RiskKickJob implements Runnable {

    /** 默认周期：15 秒与快照轮询同频，封禁的最大延迟就是一个周期。 */
    public static final long DEFAULT_PERIOD_SECONDS = 15L;

    private final java.util.function.LongSupplier clockMs;

    RiskKickJob(java.util.function.LongSupplier clockMs) {
        this.clockMs = clockMs == null ? System::currentTimeMillis : clockMs;
    }

    /** 装配一个生产实例（读在线表、区服 Redis 与跨节点踢人）。 */
    public static RiskKickJob production() {
        return new RiskKickJob(System::currentTimeMillis);
    }

    /**
     * 注册到主调度器。
     *
     * @param periodSeconds 周期（秒）；{@code <= 0} 用默认值
     */
    public static void register(long periodSeconds) {
        long period = periodSeconds <= 0 ? DEFAULT_PERIOD_SECONDS : periodSeconds;
        SchedulerManager.Schedulor.register(new JobContext(production(), ScheduleType.WithFixedDelay,
                period * 1000L, period * 1000L, TimeUnit.MILLISECONDS, "RiskKick"));
    }

    @Override
    public void run() {
        List<Long> online;
        try {
            online = UserService.instance.getOnlineUserIdList();
        } catch (RuntimeException e) {
            MainLogger.defaultLog.warn("<RiskKickJob> 读在线列表失败，本轮跳过", e);
            return;
        }
        if (online == null || online.isEmpty()) {
            return;
        }
        Zone zone;
        RedisNode redis;
        try {
            zone = ZoneService.instance.getDefaultZone();
            redis = zone == null ? null : zone.getRedisNode(RedisNames.SESSION);
        } catch (RuntimeException e) {
            MainLogger.defaultLog.warn("<RiskKickJob> 读区服/Redis 失败，本轮跳过", e);
            return;
        }
        long now = clockMs.getAsLong();
        for (Long userId : online) {
            if (userId == null) {
                continue;
            }
            try {
                String reason = reasonToKick(redis, userId, now);
                if (reason != null) {
                    kick(userId, reason);
                }
            } catch (RuntimeException e) {
                MainLogger.defaultLog.warn("<RiskKickJob> 处理玩家失败，继续下一位 userId={}", userId, e);
            }
        }
    }

    /** 需要踢的原因；不需要踢返回 {@code null}。 */
    String reasonToKick(RedisNode redis, long userId, long now) {
        RiskLevel level = RiskRuntime.levelOf(userId);
        if (level != null && level.ordinal() >= RiskLevel.L6_BAN.ordinal()) {
            return "l6:" + level.name();
        }
        if (redis != null) {
            String raw = redis.get(RiskDenyKeys.key("u", Long.toString(userId)));
            if (raw != null) {
                try {
                    long until = Long.parseLong(raw.trim());
                    if (until > now) {
                        return "deny:" + until;
                    }
                } catch (NumberFormatException ignored) {
                    // 脏值等同没有拒绝（与登录侧一致）。
                }
            }
        }
        return null;
    }

    private static void kick(long userId, String reason) {
        String requestId = "risk-kick-" + userId + "-" + reason;
        UserCallDispatcher.Outcome outcome;
        java.util.Optional<UserCallDispatcher> dispatcher = UserCallRuntime.current();
        if (dispatcher.isPresent()) {
            outcome = dispatcher.get().kickOut(userId, UserConst.KICK_OUT_PROMPT_ADMIN_KICK_OUT, requestId);
        } else {
            boolean kicked = UserService.instance.kickOutUser4Amdin(userId, UserConst.KICK_OUT_PROMPT_ADMIN_KICK_OUT);
            outcome = new UserCallDispatcher.Outcome(kicked, UserCallDispatcher.Outcome.OK, "local");
        }
        MainLogger.defaultLog.info("<RiskKickJob> 风控踢人 userId={} reason={} outcome={} detail={}",
                userId, reason, outcome.reason(), outcome.detail());
    }
}
