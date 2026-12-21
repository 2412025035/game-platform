package com.zyd.game.loginserver.risk;

import java.util.concurrent.atomic.AtomicLong;

import com.zyd.game.redis.RedisNode;
import com.zyd.game.risk.RiskEntitySignal;

/**
 * <b>登录服信号发布器（来源 {@code ls}）</b>：把登录期观察到的证据写到会话 Redis，
 * 由决策面（GM）按来源分键读回并合并。
 *
 * <h2>写什么</h2>
 * <ul>
 *   <li>{@code rs:sig:a:<accountId>:ls}：账号维度（关联账号数、信任档位）。</li>
 *   <li>{@code rs:sig:i:<ip>:ls}：来源 IP 维度（关联账号数）。</li>
 * </ul>
 * 设备维度由 {@code DeviceProfileRecorder} 维护自己的档案，这里不重复持有设备 id 的解析，
 * 避免两处各算一份指纹。
 *
 * <h2>为什么 fail-open</h2>
 * 与登录入口的其它旁路数据一致：信号是分析数据，不是玩家请求的必要条件。
 * 存储抖动只记 WARN 并计数，绝不影响登录结果。
 *
 * <p><b>并发</b>：{@link RedisNode} 线程安全，计数用原子变量。
 */
public final class LoginSignalPublisher {

    /** 登录服来源短名（与游戏服的 {@code gs} 区分）。 */
    public static final String SOURCE = "ls";

    /** 每 N 次失败打一条 WARN。 */
    private static final int WARN_EVERY = 100;

    private final RedisNode redis;

    private final String product;

    private final int ttlSeconds;

    private final AtomicLong failures = new AtomicLong();

    public LoginSignalPublisher(RedisNode redis) {
        this(redis, RiskEntitySignal.DEFAULT_PRODUCT, RiskEntitySignal.DEFAULT_TTL_SECONDS);
    }

    public LoginSignalPublisher(RedisNode redis, int ttlSeconds) {
        this(redis, RiskEntitySignal.DEFAULT_PRODUCT, ttlSeconds);
    }

    /**
     * @param product 产品短名（键前缀 {@code rs:<product>:sig:...}）；{@code null / 空} 用默认值
     */
    public LoginSignalPublisher(RedisNode redis, String product, int ttlSeconds) {
        if (redis == null) {
            throw new IllegalArgumentException("redis 不能为空");
        }
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("ttlSeconds 必须为正");
        }
        this.redis = redis;
        this.product = product == null || product.isBlank()
                ? RiskEntitySignal.DEFAULT_PRODUCT : product.trim();
        this.ttlSeconds = ttlSeconds;
    }

    /**
     * 发布一次登录的证据。
     *
     * @param accountId       账号 id；{@code <= 0} 时不写
     * @param clientIp        来源 IP；{@code null / 空} 时跳过 IP 维度
     * @param accountsOnDevice 该设备累计账号数；{@code 0} = 未知
     * @param trustTier       信任档位名；{@code null} = 不评估
     * @param nowMs           计数窗口起点（毫秒）
     */
    public void publish(long accountId, String clientIp, long accountsOnDevice,
                        String trustTier, long nowMs) {
        String trust = trustTier == null || trustTier.isBlank() ? "BASIC" : trustTier;
        if (accountId > 0) {
            write(new RiskEntitySignal("a", Long.toString(accountId), SOURCE, nowMs,
                    Math.max(0, accountsOnDevice), 0, 0, 0, 0, -1, trust));
        }
        if (clientIp != null && !clientIp.isBlank()) {
            write(new RiskEntitySignal("i", clientIp.trim(), SOURCE, nowMs,
                    Math.max(0, accountsOnDevice), 0, 0, 0, 0, -1, trust));
        }
    }

    private void write(RiskEntitySignal signal) {
        try {
            redis.setex(RiskEntitySignal.key(product, signal.type(), signal.id(), signal.src()),
                    signal.encode(), ttlSeconds);
        } catch (RuntimeException e) {
            long n = failures.incrementAndGet();
            if (n % WARN_EVERY == 1) {
                org.slf4j.LoggerFactory.getLogger("login.risk-signal")
                        .warn("信号写入失败（累计 {} 次）：{}", n, e.getMessage());
            }
        }
    }

    /** 累计写入失败次数（监控/测试用）。 */
    public long failures() {
        return failures.get();
    }
}
