package com.zyd.game.actor.pool;

import java.time.Duration;
import java.util.Objects;

/**
 * 邮箱满时的<b>有界重试</b>策略：可选、显式、上界可算。默认不重试（{@link #NONE}）。
 * <p>
 * <b>它解决什么</b>：{@code submit*} 在邮箱满时同步抛
 * {@link java.util.concurrent.RejectedExecutionException}，调用点当场面对「重试 / 降级 / 丢弃」三选一。
 * 对「一条都不能少、但晚几十毫秒无所谓」的写操作，让每个调用点各写一遍重试循环既重复、
 * 又容易写成无界等待（{@code while (true) { try ... } }）；这里把上界收进一个不可变值。
 * <p>
 * <b>它不解决什么</b>：重试发生在<b>调用方线程</b>上（{@code LockSupport.parkNanos}），
 * 所以只在调用方负担得起这段时间时才该用 —— 不要在 Netty IO 线程、也不要在大额度上重试，
 * 那等于把背压变成整条链路停摆。同理 {@code invoke*}（有返回值）没有重试重载：
 * 它的失败已经由 future 表达，重试请在 {@code whenComplete} 回调里再提交一次。
 * <p>
 * <b>上界怎么算</b>：第 i 次重试（i 从 1 起）等待 {@code baseBackoff × 2^(i-1)}，
 * 最多放大到 {@code baseBackoff × 8}。例：{@code of(3, Duration.ofMillis(1))}
 * 最坏总等待 1 + 2 + 4 = 7ms；{@code of(5, Duration.ofMillis(1))} 最坏 1 + 2 + 4 + 8 + 8 = 23ms。
 * 这两个数字是选用例的判据（见 {@code ActorBackpressureRetryTest} 的实测断言）。
 * <p>
 * <b>失败形态不变</b>：重试耗尽后抛出的仍是原来那个异常（类型与消息逐字相同）。
 * 也就是说重试<b>不改变语义，只改变什么时候放弃</b>，所以把 {@link #NONE} 换成有界重试时，
 * 调用点已有的 {@code catch (RejectedExecutionException e)} 分支不需要改。
 * <p>
 * <b>并发约定</b>：本类型不可变，可跨线程复用；它本身不持有任何资源，也不做任何阻塞。
 */
public final class ActorSubmitRetry {

    /**
     * 不重试。它与没有这个特性时的行为逐字相同（第一次被拒就抛），是默认策略。
     */
    public static final ActorSubmitRetry NONE = new ActorSubmitRetry(0, Duration.ZERO);

    /**
     * 退避最多放大到 base 的 8 倍（即最多左移 3 位）。
     * <p>
     * 为什么封顶：这是<b>在调用方线程上</b>等的时长，再长就从「让一下」变成「链路停摆」。
     * 想要更长的总等待，应该增加重试次数而不是拉大单次退避 —— 次数多至少还能在中途被拒后
     * 立刻得到结论，而单次长睡一旦开始就无法中断（{@code parkNanos} 只在中断时提前返回）。
     */
    private static final int MAX_BACKOFF_SHIFT = 3;

    /**
     * 重试次数上限。防止调用点误传「等到天荒地老」的值：
     * 100 次配 1ms 起退避最坏约 0.8 秒，已经超过任何合理的同步提交等待。
     */
    private static final int MAX_RETRIES_LIMIT = 100;

    /**
     * 单次退避上限。理由同上：base 取到 1 秒时，第一次重试就要睡 1 秒，
     * 那已经不是「重试」而是「阻塞式背压」，应该由调用方自己用队列或 MQ 表达。
     */
    private static final Duration MAX_BASE_BACKOFF = Duration.ofSeconds(1);

    private final int maxRetries;
    private final long baseBackoffNanos;

    private ActorSubmitRetry(int maxRetries, Duration baseBackoff) {
        this.maxRetries = maxRetries;
        this.baseBackoffNanos = baseBackoff.toNanos();
    }

    /**
     * 构造一个有界重试策略。
     *
     * @param maxRetries  被拒后最多再试几次；{@code 0} 等价于 {@link #NONE}
     * @param baseBackoff 第一次重试前的退避（后续按 2 的幂放大，最多 8 倍）；{@code Duration.ZERO} 表示立刻重试
     * @return 不可变策略
     * @throws IllegalArgumentException      maxRetries 越界（0~100）或 baseBackoff 为负
     * @throws NullPointerException          baseBackoff 为 null
     */
    public static ActorSubmitRetry of(int maxRetries, Duration baseBackoff) {
        Objects.requireNonNull(baseBackoff, "baseBackoff must not be null");
        if (maxRetries < 0 || maxRetries > MAX_RETRIES_LIMIT) {
            throw new IllegalArgumentException(
                    "maxRetries out of range: " + maxRetries + ", expected 0.." + MAX_RETRIES_LIMIT);
        }
        if (baseBackoff.isNegative()) {
            throw new IllegalArgumentException("baseBackoff must not be negative: " + baseBackoff);
        }
        if (baseBackoff.compareTo(MAX_BASE_BACKOFF) > 0) {
            throw new IllegalArgumentException(
                    "baseBackoff too large: " + baseBackoff + ", expected <= " + MAX_BASE_BACKOFF
                            + "（再长就不是重试而是阻塞式背压，请在调用方自己排队或走 MQ）");
        }
        return maxRetries == 0 ? NONE : new ActorSubmitRetry(maxRetries, baseBackoff);
    }

    /** 被拒后还会再试几次；{@code 0} 表示第一次被拒就放弃。 */
    public int maxRetries() {
        return maxRetries;
    }

    /** 第一次重试前的退避时长。 */
    public Duration baseBackoff() {
        return Duration.ofNanos(baseBackoffNanos);
    }

    /** 是否真的会重试。{@code false} 时提交路径与没有这个特性时完全一致。 */
    public boolean enabled() {
        return maxRetries > 0;
    }

    /**
     * 第 {@code attempt} 次重试（从 1 起）应等待多少纳秒：{@code base × 2^(attempt-1)}，
     * 最多放大到 {@code base × 8}。
     * <p>
     * 留给框架内部使用（提交路径按它做 {@code parkNanos}）。公开是因为实现与门面分属两个包，
     * 而退避表必须只有一处定义 —— 复制一份到实现包里，两边迟早算得不一样。
     *
     * @param attempt 第几次重试，1 起
     * @return 等待纳秒数
     */
    public long backoffNanosForAttempt(int attempt) {
        if (attempt <= 0 || baseBackoffNanos == 0L) {
            return 0L;
        }
        int shift = Math.min(attempt - 1, MAX_BACKOFF_SHIFT);
        return baseBackoffNanos << shift;
    }

    @Override
    public String toString() {
        return "ActorSubmitRetry{maxRetries=" + maxRetries + ", baseBackoff=" + baseBackoff() + '}';
    }
}
