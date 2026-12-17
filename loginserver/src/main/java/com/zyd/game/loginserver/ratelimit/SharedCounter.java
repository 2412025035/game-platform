package com.zyd.game.loginserver.ratelimit;

/**
 * <b>跨实例计数器端口</b>：按窗口自增并返回自增后的值。
 *
 * <h2>为什么需要它</h2>
 * {@link TokenBucketRateLimiter} / {@link DimensionRateLimiter} 的桶都在进程内存里：
 * 部署多个登录网关实例时，每个实例各放各的，实际额度会乘以实例数。
 * 共享计数放到所有实例都能读写的存储（当前是会话 Redis）里，额度才是全局的。
 *
 * <h2>失败语义</h2>
 * 存储不可用抛运行时异常，由调用方决定（本项目在登录入口选择 fail-open，见 {@link RateLimitService}）。
 * <b>不能返回 0 假装成功</b>：那等于把限流悄悄关掉。
 */
public interface SharedCounter {

    /**
     * 在 {@code windowSeconds} 的固定窗口里自增 {@code key} 并返回当前值。
     *
     * <p>窗口从第一次自增开始计时；同一个 key 的后续自增不再刷新窗口。
     *
     * @param key           计数键（调用方保证非空）
     * @param windowSeconds 窗口长度（秒，必须为正）
     * @return 本窗口内自增后的值（从 1 开始）
     */
    long increment(String key, int windowSeconds);
}
