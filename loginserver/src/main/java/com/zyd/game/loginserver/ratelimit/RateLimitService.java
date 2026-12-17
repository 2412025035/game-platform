package com.zyd.game.loginserver.ratelimit;

import java.util.Objects;

/**
 * <b>共享限流服务</b>：把请求按维度记到跨实例计数上，返回 {@link RateLimitDecision} 三态。
 *
 * <h2>与进程内限流的分工</h2>
 * {@link RateLimiter} 先做进程内的令牌桶（零网络开销、挡住瞬时洪峰）；
 * 本类做跨实例的窗口计数（多实例部署时额度才是全局的）。
 * 两层叠加：进程内负责「快」，共享计数负责「准」。
 *
 * <h2>soft / hard 两档</h2>
 * 同一维度在同一个窗口内：
 * <ul>
 *   <li>计数 {@code <= soft}：{@link RateLimitDecision#ALLOW}</li>
 *   <li>{@code soft < 计数 <= hard}：{@link RateLimitDecision#CHALLENGE}（人机校验）</li>
 *   <li>计数 {@code > hard}：{@link RateLimitDecision#REJECT}</li>
 * </ul>
 * 软阈值才是常态防线（正常玩家几乎碰不到），硬阈值只挡明显的脚本。
 *
 * <h2>fail-open</h2>
 * 计数器不可用时返回 {@link RateLimitDecision#ALLOW} 并吞掉异常：登录入口不能因为
 * 风控存储抖动而整体不可用（进程内限流仍然生效）。这与「计数器服务本身」的选择不同，
 * 后者把异常抛给调用方，由入口决定怎么处理。
 *
 * <p>空维度键不判（与 {@link DimensionRateLimiter} 一致）：拿不到设备时不能把所有玩家
 * 算进同一个计数。
 */
public final class RateLimitService {

    private final SharedCounter counter;
    private final int windowSeconds;
    private final long softLimit;
    private final long hardLimit;

    /**
     * @param counter       共享计数器
     * @param windowSeconds 窗口长度（秒）
     * @param softLimit     软阈值（超过要求校验；必须 &lt;= hardLimit）
     * @param hardLimit     硬阈值（超过直接拒绝）
     */
    public RateLimitService(SharedCounter counter, int windowSeconds, long softLimit, long hardLimit) {
        this.counter = Objects.requireNonNull(counter, "counter");
        if (windowSeconds <= 0) {
            throw new IllegalArgumentException("windowSeconds 必须为正：" + windowSeconds);
        }
        if (softLimit < 0 || hardLimit < softLimit) {
            throw new IllegalArgumentException(
                    "阈值非法（要求 0 <= soft <= hard）：soft=" + softLimit + " hard=" + hardLimit);
        }
        this.windowSeconds = windowSeconds;
        this.softLimit = softLimit;
        this.hardLimit = hardLimit;
    }

    /**
     * 记一次请求并给出决策。
     *
     * @param dimensionKey 已带前缀的维度键（见 {@link DimensionRateLimiter#key}）；空 = 不判、放行
     * @return 三态决策；计数器不可用时 fail-open 为 {@link RateLimitDecision#ALLOW}
     */
    public RateLimitDecision check(String dimensionKey) {
        if (dimensionKey == null || dimensionKey.isBlank()) {
            return RateLimitDecision.ALLOW;
        }
        long count;
        try {
            count = counter.increment(dimensionKey.trim(), windowSeconds);
        } catch (RuntimeException e) {
            return RateLimitDecision.ALLOW;
        }
        if (count > hardLimit) {
            return RateLimitDecision.REJECT;
        }
        if (count > softLimit) {
            return RateLimitDecision.CHALLENGE;
        }
        return RateLimitDecision.ALLOW;
    }

    /** 窗口长度（秒），用例与文档对齐用。 */
    public int windowSeconds() {
        return windowSeconds;
    }

    /** 软阈值。 */
    public long softLimit() {
        return softLimit;
    }

    /** 硬阈值。 */
    public long hardLimit() {
        return hardLimit;
    }
}
