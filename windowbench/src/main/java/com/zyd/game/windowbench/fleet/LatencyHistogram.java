package com.zyd.game.windowbench.fleet;

import java.util.Arrays;

/**
 * 延迟直方图：按桶累计，能给分位数，且内存<b>固定</b>。
 * <p>
 * 为什么不直接存所有样本再排序：
 * 压测一场下来是几百万次请求，每个样本 8 字节就是几十 MB，乘上每个虚拟玩家各自的样本集
 * 会直接把堆打满 —— 那时压出来的"承载量"其实是压测端 OOM 前的最后一个数字。
 * 桶计数只需要 1152 个 long（9KB），无论跑多久都不会涨。
 *
 * <h2>精度</h2>
 * <ul>
 *   <li>小于 256（微秒）的值<b>逐个精确记录</b>；</li>
 *   <li>更大的值按 2 的幂分 16 段，相对误差 ≤ 1/16 ≈ 6.25%。</li>
 * </ul>
 * 对"承载力应该定多少"这个问题，6% 的误差远小于压测本身的波动，也小于网络抖动，
 * 但换来的是完全不会因为样本量而失效。
 *
 * <h2>单位</h2>
 * 一律<b>微秒</b>。用微秒而不是纳秒：纳秒精度在毫秒级延迟上没有信息量，
 * 而微秒让 0~256 这段能精确覆盖"本机/局域网快请求"这个最需要看清的区间。
 */
public final class LatencyHistogram {

    /**
     * 精确记录的上界（微秒）：小于它的值一个占一个桶。
     */
    private static final int EXACT_LIMIT = 256;
    /**
     * 每个 2 的幂区间分成的段数（16 → 相对误差 ≤ 6.25%）。
     */
    private static final int SUB_BUCKETS = 16;
    private static final int LOG_SUB = 4;
    /**
     * 最高可表示的 2 的幂。
     * <p>
     * 必须是 62 而不是 63：{@code 1L << 63} 在 long 里是负数，桶的上界会直接变成负值，
     * 分位数表就废了。封在 62 时最高的桶刚好覆盖到 {@code Long.MAX_VALUE}（微秒），
     * 也就是约 292 年，对压测来说绰绰有余。
     */
    private static final int MAX_MSB = 62;
    private static final int BUCKETS = EXACT_LIMIT + (MAX_MSB - 8 + 1) * SUB_BUCKETS;

    private final long[] counts = new long[BUCKETS];
    private long total;
    private long sumMicros;
    private long maxMicros;

    /**
     * 记录一次延迟。
     *
     * @param micros 延迟（微秒）；负数视为 0
     */
    public void record(long micros) {
        long value = Math.max(0, micros);
        counts[indexOf(value)]++;
        total++;
        sumMicros += value;
        if (value > maxMicros) {
            maxMicros = value;
        }
    }

    /**
     * 把另一份直方图并进本份。
     * <p>
     * 每个虚拟玩家各自累计（线程私有，零争用），最后一次性合并 —— 这是压测端的标准做法：
     * 采集路径不加锁，才不会让测量本身成为瓶颈。
     */
    public void merge(LatencyHistogram other) {
        if (other == null || other.total == 0) {
            return;
        }
        for (int i = 0; i < BUCKETS; i++) {
            counts[i] += other.counts[i];
        }
        total += other.total;
        sumMicros += other.sumMicros;
        if (other.maxMicros > maxMicros) {
            maxMicros = other.maxMicros;
        }
    }

    public long count() {
        return total;
    }

    public long maxMicros() {
        return maxMicros;
    }

    public double meanMicros() {
        return total == 0 ? 0.0 : (double) sumMicros / total;
    }

    /**
     * 分位数（微秒）。返回的是该桶的<b>上界</b>，且不超过精确记录的最大值，
     * 因此略微保守（不会低估延迟），也不会出现"p99 比最大还大"这种自相矛盾。
     *
     * @param percentile 0.0 ~ 1.0，例如 0.99
     */
    public long percentileMicros(double percentile) {
        if (total == 0) {
            return 0;
        }
        double clamped = Math.max(0.0, Math.min(1.0, percentile));
        long target = (long) Math.ceil(clamped * total);
        if (target <= 0) {
            target = 1;
        }
        long seen = 0;
        for (int i = 0; i < BUCKETS; i++) {
            seen += counts[i];
            if (seen >= target) {
                return boundWithinMax(i);
            }
        }
        return boundWithinMax(BUCKETS - 1);
    }

    /**
     * 桶上界与精确最大值取小。
     * <p>
     * 为什么要夹这一下：真分位数不可能超过最大值，而桶上界可能超过它 ——
     * 例如最大值 1050µs 落在上界 1151µs 的桶里，p99 直接返回 1151，报告里就出现"p99 大于最大"，
     * 读者只会认为分位数算错了（实测还让 {@code PlayerFleetTest} 偶发失败，取决于样本落点）。
     * 夹取不会低估：真值必然 ≤ 最大值，所以取小之后仍然是保守估计。
     */
    private long boundWithinMax(int index) {
        return Math.min(upperBoundMicros(index), maxMicros);
    }

    public void reset() {
        Arrays.fill(counts, 0);
        total = 0;
        sumMicros = 0;
        maxMicros = 0;
    }

    /**
     * 值 → 桶下标。负数按 0 处理（{@link #record} 已经夹过，但这个方法本身也必须是全定义域安全的）。
     */
    static int indexOf(long value) {
        if (value < EXACT_LIMIT) {
            return (int) Math.max(0, value);
        }
        int msb = 63 - Long.numberOfLeadingZeros(value);
        int sub = (int) ((value - (1L << msb)) >>> (msb - LOG_SUB));
        return EXACT_LIMIT + (msb - 8) * SUB_BUCKETS + sub;
    }

    /**
     * 桶下标 → 该桶覆盖区间的上界（含）。
     */
    static long upperBoundMicros(int index) {
        if (index < EXACT_LIMIT) {
            return index;
        }
        int offset = index - EXACT_LIMIT;
        int msb = offset / SUB_BUCKETS + 8;
        int sub = offset % SUB_BUCKETS;
        return (1L << msb) + (long) (sub + 1) * (1L << (msb - LOG_SUB)) - 1;
    }

    static int bucketCount() {
        return BUCKETS;
    }
}
