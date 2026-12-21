package com.zyd.game.gameserver.risk;

import java.util.concurrent.atomic.AtomicLong;

import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.redis.RedisNode;
import com.zyd.game.risk.RiskEntitySignal;
import com.zyd.game.risk.RiskSignalWriter;

/**
 * <b>决策面信号写入端（游戏服）</b>：把实体信号覆盖写到会话 Redis。
 *
 * <h2>设计要点</h2>
 * <ul>
 *   <li><b>覆盖写 + TTL</b>：用 {@code SETEX}，一个实体一个键。上游的计数窗口负责衰减，
 *       键只负责传输最新窗口；写入方停摆时键在 {@link RiskEntitySignal#DEFAULT_TTL_SECONDS} 后消失，
 *       决策面不会读到永久脏数据。</li>
 *   <li><b>失败不影响主流程</b>：Redis 异常只记 WARN 并计数，每 N 次才打一条，
 *       避免存储抖动时刷屏。风控信号是分析数据，不是玩家请求的必要条件。</li>
 *   <li><b>会话节点由调用方注入</b>：本类不知道 zone 如何解析 Redis，方便单测用假节点。</li>
 * </ul>
 *
 * <p><b>并发</b>：{@link RedisNode} 本身线程安全，计数用原子变量。
 */
public final class RedisRiskSignalWriter implements RiskSignalWriter {

    /** 每 N 次失败打一条 WARN。 */
    private static final int WARN_EVERY = 100;

    private final RedisNode redis;
    private final String product;
    private final int ttlSeconds;
    private final AtomicLong failures = new AtomicLong();

    public RedisRiskSignalWriter(RedisNode redis) {
        this(redis, RiskEntitySignal.DEFAULT_PRODUCT, RiskEntitySignal.DEFAULT_TTL_SECONDS);
    }

    public RedisRiskSignalWriter(RedisNode redis, int ttlSeconds) {
        this(redis, RiskEntitySignal.DEFAULT_PRODUCT, ttlSeconds);
    }

    /**
     * @param product 产品短名（键前缀 {@code rs:<product>:sig:...}）；{@code null / 空} 用默认值
     */
    public RedisRiskSignalWriter(RedisNode redis, String product, int ttlSeconds) {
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

    @Override
    public void write(RiskEntitySignal signal) {
        try {
            redis.setex(RiskEntitySignal.key(product, signal.type(), signal.id(), signal.src()),
                    signal.encode(), ttlSeconds);
        } catch (RuntimeException e) {
            long n = failures.incrementAndGet();
            if (n % WARN_EVERY == 1) {
                EngineLogger.defaultLog.warn("<RiskSignal> 写入失败（累计 {} 次）：{}", n, e.getMessage());
            }
        }
    }

    /** 累计写入失败次数（监控/测试用）。 */
    public long failures() {
        return failures.get();
    }
}
