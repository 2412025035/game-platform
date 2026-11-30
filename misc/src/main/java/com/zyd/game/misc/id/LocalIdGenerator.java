package com.zyd.game.misc.id;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * <b>单进程 Id 生成器</b>：{@code 41 位毫秒时间戳 | 10 位节点号 | 12 位序列号}，共 63 位（恒正）。
 *
 * <h2>为什么不直接用「毫秒时间戳」</h2>
 * 同一毫秒会生成多个 Id，纯时间戳必然撞号；12 位序列号让同一毫秒内可以发 4096 个。
 * 序列号用尽时<b>自旋等到下一毫秒</b>（不能回绕，回绕就会撞号）。
 *
 * <h2>节点号为什么必须由调用方给</h2>
 * 节点号是「多进程不撞号」的唯一保证。若在这里读全局配置，用例就没法用两个不同节点号
 * 验证「不撞号」，而那条正是本类最重要的断言。
 * 同一环境内每个进程必须拿到<b>不同</b>的节点号（0~1023）；配错的表现是偶发覆盖。
 *
 * <h2>时间倒退怎么办</h2>
 * 时钟被回拨（NTP 调整 / 手工改时间）时，本类<b>沿用上一次的时间戳</b>继续发号：
 * 既不抛异常让业务停摆，也不发出比已发出的更小的值。
 * 代价：回拨期间生成的 Id 不再反映真实时间，但<b>仍然唯一且递增</b>。
 *
 * <p><b>并发</b>：内部 {@link AtomicLong} + CAS 自旋，无锁。
 */
public final class LocalIdGenerator implements IdGenerator {

    /** 2024-01-01T00:00:00Z：41 位从此刻起算可用约 69 年，同时让 Id 更短。 */
    static final long EPOCH_MS = 1_704_067_200_000L;

    private static final int NODE_BITS = 10;
    private static final int SEQUENCE_BITS = 12;
    private static final long MAX_NODE = (1L << NODE_BITS) - 1;
    private static final long MAX_SEQUENCE = (1L << SEQUENCE_BITS) - 1;

    private final long nodeId;
    private final LongSupplier clockMs;

    private final AtomicLong lastTimestamp = new AtomicLong(-1L);
    private final AtomicLong lastSequence = new AtomicLong(0L);

    /**
     * @param nodeId  节点号（0~1023），同一环境内每个进程必须不同
     * @param clockMs 时钟（用例注入，便于测「同毫秒」与「时间倒退」）
     */
    public LocalIdGenerator(long nodeId, LongSupplier clockMs) {
        if (nodeId < 0 || nodeId > MAX_NODE) {
            throw new IllegalArgumentException("节点号必须在 0~" + MAX_NODE + "：" + nodeId);
        }
        this.nodeId = nodeId;
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs 不能为 null");
    }

    /** 生产构造：系统时钟。 */
    public LocalIdGenerator(long nodeId) {
        this(nodeId, System::currentTimeMillis);
    }

    @Override
    public long next() {
        while (true) {
            long last = lastTimestamp.get();
            long relative = clockMs.getAsLong() - EPOCH_MS;
            if (relative < 0) {
                // 系统时钟早于 2024-01-01：继续算下去会得到**负数** Id，
                // 而负 id 在下游会以「mailId 必须为正」这种最难归因的方式失败。
                // 当场报错并指名真实原因。
                throw new IllegalStateException("系统时钟早于 Id 纪元（2024-01-01T00:00:00Z），"
                        + "无法生成合法 Id：请检查机器时间（当前时钟偏移 " + (-relative) + " ms 之前）");
            }
            long now = last > relative ? last : relative;
            if (now == last) {
                long sequence = lastSequence.get() + 1;
                if (sequence > MAX_SEQUENCE) {
                    // 本毫秒序列号用尽：等下一毫秒，不能回绕
                    Thread.onSpinWait();
                    continue;
                }
                if (lastSequence.compareAndSet(sequence - 1, sequence)) {
                    return compose(now, sequence);
                }
                continue;
            }
            if (lastTimestamp.compareAndSet(last, now)) {
                lastSequence.set(0L);
                return compose(now, 0L);
            }
        }
    }

    private long compose(long timestamp, long sequence) {
        return (timestamp << (NODE_BITS + SEQUENCE_BITS)) | (nodeId << SEQUENCE_BITS) | sequence;
    }
}
