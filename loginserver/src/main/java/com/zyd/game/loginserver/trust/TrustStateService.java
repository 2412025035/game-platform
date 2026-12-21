package com.zyd.game.loginserver.trust;

import java.time.LocalDate;
import java.util.Objects;

import com.zyd.game.redis.RedisNode;

/**
 * <b>账号信任状态（登录期旁路）</b>：记录连续登录天数，并按 {@link com.zyd.game.risk.AccountTrustPolicy}
 * 给出档位。
 *
 * <h2>键结构</h2>
 * <ul>
 *   <li>{@code rt:days:<accountId>}：连续登录天数（计数器，带 TTL）。</li>
 *   <li>{@code rt:last:<accountId>}：上次登录的日期（{@code yyyy-MM-dd}），用于判断是否连续。</li>
 * </ul>
 *
 * <h2>为什么按「自然日」而不是「时间差」</h2>
 * 玩家一天登录多次不该加速升级；隔天登录才算连续。用日期字符串比较，
 * 不依赖服务器时区差之外的精确时刻，也不需要额外的时钟注入。
 *
 * <h2>同一设备多号</h2>
 * 设备账号数由 {@code DeviceProfileRecorder} 记录，调用方把它传进来；
 * 本类不重复持有设备维度，避免两个地方各记一份数、最后对不上。
 *
 * <h2>失败语义</h2>
 * 与登录入口的旁路数据一致：存储抖动时吞掉异常，返回 {@code null}（不改变登录结果），
 * 由调用方决定是否回落到「基础档」。
 */
public final class TrustStateService {

    /** 连续登录天数键前缀。 */
    public static final String DAYS_PREFIX = "rt:days:";

    /** 上次登录日期键前缀。 */
    public static final String LAST_PREFIX = "rt:last:";

    /** 状态保留时间：与设备档案同量级，长时间不登录后重新积累。 */
    public static final int DEFAULT_TTL_SECONDS = 30 * 24 * 3600;

    private final RedisNode redis;
    private final com.zyd.game.risk.AccountTrustPolicy policy;
    private final int ttlSeconds;
    private final java.time.Clock clock;

    public TrustStateService(RedisNode redis, com.zyd.game.risk.AccountTrustPolicy policy) {
        this(redis, policy, DEFAULT_TTL_SECONDS, java.time.Clock.systemDefaultZone());
    }

    /**
     * @param redis     会话 Redis
     * @param policy    信任策略
     * @param ttlSeconds 状态保留时间（秒）
     * @param clock     时钟（用例注入固定日期）
     */
    public TrustStateService(RedisNode redis, com.zyd.game.risk.AccountTrustPolicy policy,
                             int ttlSeconds, java.time.Clock clock) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("ttlSeconds 必须为正：" + ttlSeconds);
        }
        this.ttlSeconds = ttlSeconds;
    }

    /**
     * 记一次登录并评估档位。
     *
     * @param accountId       账号 id（必须为正）
     * @param realName        是否已实名
     * @param accountsOnDevice 该设备累计账号数；{@code 0} = 未知
     * @return 档位；存储不可用时为 {@code null}（不改变登录结果）
     */
    public com.zyd.game.risk.TrustTier record(long accountId, boolean realName, long accountsOnDevice) {
        if (accountId <= 0) {
            return null;
        }
        String daysKey = DAYS_PREFIX + accountId;
        String lastKey = LAST_PREFIX + accountId;
        try {
            String today = LocalDate.now(clock).toString();
            String last = redis.get(lastKey);
            int days;
            if (today.equals(last)) {
                // 同一天重复登录：不加速。
                days = parse(redis.get(daysKey));
            } else if (last != null && LocalDate.parse(last).plusDays(1).toString().equals(today)) {
                days = parse(redis.get(daysKey)) + 1;
            } else {
                // 首次登录或断档：从 1 重新开始。
                days = 1;
            }
            redis.setex(daysKey, Integer.toString(days), ttlSeconds);
            redis.setex(lastKey, today, ttlSeconds);
            return policy.evaluate(realName, days, accountsOnDevice);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 当前连续登录天数（读取用）；存储不可用或不存在时为 0。 */
    public int consecutiveDays(long accountId) {
        try {
            return parse(redis.get(DAYS_PREFIX + accountId));
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static int parse(String raw) {
        if (raw == null) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            // 键被别的用途占用了：按 0 处理，不把脏数据当连续天数。
            return 0;
        }
    }

    /** 策略（供测试与运维展示）。 */
    public com.zyd.game.risk.AccountTrustPolicy policy() {
        return policy;
    }
}
