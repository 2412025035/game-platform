package com.zyd.game.actor.pool;

/**
 * 模块并发额度的<b>自动扩容</b>策略：可选、显式、有上限。默认 {@link #none()} 不扩容。
 * <p>
 * <b>它解决什么</b>：{@code <Module maxConcurrentTasks>} 只能靠人估计。估小了的表现是
 * 「不报错，只是慢」—— 精确信号是 {@code ModulePermitStats#deniedAcquires()}（被额度挡回去的次数），
 * 但过去没人照着它改数：{@code ModulePermitReporter} 只在日志里写「考虑加大」。
 * 打开这个策略后，周期上报发现 {@code denied > 0} 就当场把额度按比例抬高一步。
 * <p>
 * <b>为什么必须显式打开</b>：额度是"按模块分配窗口"的手段，自动改动会让容量变得不可预期；
 * 而且额度校准依赖流量，压测/低峰期看到 {@code denied} 与高峰期的含义并不相同。
 * 所以默认关闭，由模块自己在 {@code ModuleActorEntry#modulePermitExpansionPolicy()} 里声明上限。
 * <p>
 * <b>上限为什么必须写</b>：没有上限的自动扩容等于把背压变成无界内存增长（队列随之涨）。
 * 上限同时受两条约束夹住（见 {@code ModuleRegistry#tryExpandPermit}）：
 * {@code maxPermits} 与「该档位 {@code Σ(额度) <= 窗口}」—— 后者是"模块之间互不饿死"的前提，
 * 扩容绝不会突破它，只会被夹到窗口还剩的余量。
 * <p>
 * <b>并发约定</b>：不可变，可跨线程复用；扩容动作本身由周期上报线程在登记锁内完成。
 */
public final class ActorPermitExpansionPolicy {

    /** 不扩容。它与没有这个特性时的行为逐字相同，是默认策略。 */
    private static final ActorPermitExpansionPolicy NONE = new ActorPermitExpansionPolicy(0);

    /**
     * 上限的硬顶。它挡的是"把 maxPermits 写成窗口量级以外的数字"这类笔误；
     * 真正的上界仍然是窗口（{@code ModuleRegistry} 会夹住）。
     */
    private static final int MAX_PERMITS_LIMIT = 100_000;

    private final int maxPermits;

    private ActorPermitExpansionPolicy(int maxPermits) {
        this.maxPermits = maxPermits;
    }

    /** 不扩容。 */
    public static ActorPermitExpansionPolicy none() {
        return NONE;
    }

    /**
     * 允许在 {@code denied > 0} 时按步长扩容，最多扩到 {@code maxPermits}。
     *
     * @param maxPermits 额度上限；必须 {@code >= 1}
     * @throws IllegalArgumentException 越界（{@code 1 ~ 100000}）
     */
    public static ActorPermitExpansionPolicy of(int maxPermits) {
        if (maxPermits < 1 || maxPermits > MAX_PERMITS_LIMIT) {
            throw new IllegalArgumentException(
                    "maxPermits out of range: " + maxPermits + ", expected 1.." + MAX_PERMITS_LIMIT);
        }
        return new ActorPermitExpansionPolicy(maxPermits);
    }

    /** 是否允许扩容。{@code false} 时上报路径与没有这个特性时完全一致。 */
    public boolean enabled() {
        return maxPermits > 0;
    }

    /** 额度上限。 */
    public int maxPermits() {
        return maxPermits;
    }

    /**
     * 下一步的额度：{@code current + max(1, current / 2)}，但不超过 {@link #maxPermits()}。
     * <p>
     * 为什么是 +50% 而不是翻倍：翻倍在 64 起跳时会直接到 128，一次过冲就可能把窗口吃掉一大半；
     * 而 +50% 每次只多给一半，配合"每个上报周期最多扩一次"能在几个周期内逼近真实需求。
     * 为什么至少 +1：额度是 1 起步的小数字时，{@code current / 2} 会等于 0，不 +1 就永远扩不动。
     *
     * @param currentPermit 当前额度
     * @return 新额度；已到上限（或策略关闭）时返回原值
     */
    public int nextPermit(int currentPermit) {
        if (!enabled() || currentPermit >= maxPermits) {
            // 已经到顶（或超过顶：配置被调小过）时原样返回，绝不"缩"回去 ——
            // 缩额度会让已经拿着许可的执行体超发，那是另一个（危险的）动作，这里不做。
            return currentPermit;
        }
        int step = Math.max(1, currentPermit / 2);
        long target = (long) currentPermit + step;
        return target >= maxPermits ? maxPermits : (int) target;
    }

    @Override
    public String toString() {
        return enabled() ? "ActorPermitExpansionPolicy{maxPermits=" + maxPermits + '}' : "ActorPermitExpansionPolicy{none}";
    }
}
