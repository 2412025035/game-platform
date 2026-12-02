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

    /**
     * 上一次发号的<b>单一状态字</b>：高 52 位是相对纪元的毫秒，低 12 位是序列号；
     * {@code -1} 表示还没发过号。
     *
     * <p>时间戳与序列号必须放在同一个 {@link AtomicLong} 里一起 CAS。早先它们分成
     * {@code lastTimestamp} / {@code lastSequence} 两个原子量：推进毫秒时先 CAS 时间戳、
     * 再 {@code set(0)} 清序列号，而这两步之间别的线程可能已经在新毫秒上领走了序列号 1，
     * 随后那次清 0 把它抹掉，下一次发号又给出序列号 1 —— 于是<b>撞号</b>。
     * 实测（2026-12-02 全量回归）：8 线程 × 500 个、固定时钟，4000 个里撞了 3 个。
     */
    private final AtomicLong state = new AtomicLong(-1L);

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
            long relative = clockMs.getAsLong() - EPOCH_MS;
            if (relative < 0) {
                // 系统时钟早于 2024-01-01：继续算下去会得到<b>负数</b> Id，
                // 而负 id 在下游会以「mailId 必须为正」这种最难归因的方式失败。
                // 当场报错并指名真实原因。
                throw new IllegalStateException("系统时钟早于 Id 纪元（2024-01-01T00:00:00Z），"
                        + "无法生成合法 Id：请检查机器时间（当前时钟偏移 " + (-relative) + " ms 之前）");
            }
            long current = state.get();
            long lastTimestamp = current < 0 ? -1L : (current >>> SEQUENCE_BITS);
            long lastSequence = current < 0 ? -1L : (current & MAX_SEQUENCE);
            // 时间倒退时沿用上一次的时间戳（见类注释）：Id 仍然唯一且递增。
            long timestamp = Math.max(lastTimestamp, relative);
            long sequence;
            if (timestamp == lastTimestamp) {
                sequence = lastSequence + 1;
                if (sequence > MAX_SEQUENCE) {
                    // 本毫秒序列号用尽：等下一毫秒，不能回绕
                    Thread.onSpinWait();
                    continue;
                }
            } else {
                sequence = 0L;
            }
            if (state.compareAndSet(current, (timestamp << SEQUENCE_BITS) | sequence)) {
                return compose(timestamp, sequence);
            }
        }
    }

    private long compose(long timestamp, long sequence) {
        return (timestamp << (NODE_BITS + SEQUENCE_BITS)) | (nodeId << SEQUENCE_BITS) | sequence;
    }
}
