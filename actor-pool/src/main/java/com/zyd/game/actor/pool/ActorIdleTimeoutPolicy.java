package com.zyd.game.actor.pool;

import java.time.Duration;

/**
 * 参数化的空闲回收策略。我给业务这个入口，是为了让"5 分钟 / 30 分钟"之外的时长也有地方写。
 * <pre>{@code
 * @Override
 * protected ActorLifecyclePolicy mailboxLifecyclePolicyOf(ActorKey actorKey) {
 *     return new ActorIdleTimeoutPolicy("team-idle-45min", Duration.ofMinutes(45));
 * }
 * }</pre>
 * <p>
 * <b>为什么它和档位是两个类型</b>：档位是"全局唯一、可枚举、配置里能写名字"的，
 * 而本类型是"每个业务各不相同、只存在于代码里"的。混成一个类型会带来两个后果 ——
 * 要么配置里出现一堆只有某个模块认识的档位名，要么"有哪些档位"变成不可枚举。
 * <p>
 * <b>为什么不放在 {@link ActorLifecyclePolicy} 里当内部类</b>（2026-09-24）：
 * 它和档位表一样是"一种策略实现"，独立成文件后 {@code ActorLifecyclePolicy} 只剩接口本身
 * （约定与语义边界），读的人不必在同一个文件里同时看接口、枚举与实现。
 * <p>
 * 不可变（record），可以在多个邮箱之间共享：判定不读任何可变状态，只看传入的两个时间戳。
 *
 * @param name              策略名（非空白；日志与排查用，建议带上业务语义）
 * @param idleTimeout       空闲多久后允许回收；必须 &ge; 1ms
 *                           （小于 1ms 会被截断成 0，那等于"立刻可回收"，所以在构造期拒掉）
 */
public record ActorIdleTimeoutPolicy(String name, Duration idleTimeout) implements ActorLifecyclePolicy {

    public ActorIdleTimeoutPolicy {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("name must not be blank");
        }
        if (idleTimeout == null) {
            throw new IllegalArgumentException("idleTimeout must not be null");
        }
        if (idleTimeout.toMillis() <= 0L) {
            throw new IllegalArgumentException(
                    "idleTimeout must be >= 1ms (实际=" + idleTimeout
                            + "；小于 1ms 会被截断成 0，等于【立刻可回收】)");
        }
    }

    @Override
    public boolean canRecycle(long nowMillis, long lastActiveMillis) {
        return nowMillis - lastActiveMillis >= idleTimeout.toMillis();
    }
}