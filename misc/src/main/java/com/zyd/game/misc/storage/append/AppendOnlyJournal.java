package com.zyd.game.misc.storage.append;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.zyd.game.misc.storage.FlushStep;
import com.zyd.game.misc.storage.OrderedFlushTarget;
import com.zyd.game.misc.storage.WriteMode;
import com.zyd.game.misc.storage.WriteModeGuard;
import com.zyd.game.misc.writebehind.FlushTarget;

/**
 * <b>APPEND-ONLY 模式：只追加的行先入队，定时批量写库</b>。
 *
 * <h2>为什么只追加可以异步</h2>
 * 追加行之间没有「同一行被改两次」的问题：每条都是独立事实，写库只是把它登记下来。
 * 所以它可以入队、合批、重试，而不用担心覆盖 —— 前提是 {@link JournalSink} 幂等
 * （唯一键），这样重试与 outbox 回放都不会重复记账。
 *
 * <h2>队列满了怎么办</h2>
 * 三级：内存队列 → 本地 outbox（{@link Outbox}）→ 抛 {@link JournalOverflowException}。
 * 前两级不丢数据也不阻塞；到第三级（磁盘也写不进去）时调用方必须显式决定阻塞还是丢弃。
 *
 * <h2>失败语义</h2>
 * 写库失败时整批放回<b>重试队列</b>（在内存队列之前被消费），下一轮先重试它们 ——
 * 顺序不会乱，也不会丢。重试队列只由刷库线程访问，所以不需要锁。
 *
 * <h2>与「快照」的顺序</h2>
 * 日志通常必须在快照之后落库（例如命令记录早于余额落库会让重试少发）。
 * 这个顺序不在这里实现，由组合根用 {@link OrderedFlushTarget} 表达。
 *
 * <p><b>并发</b>：{@link #append(Object)} 可来自任意业务线程；
 * {@link #flush()} 只来自刷库线程；{@link #snapshotPending()} 与
 * {@link #restorePending(List)} 只在刷库停止时调用（关服/启动）。
 *
 * @param <T> 行类型
 */
public final class AppendOnlyJournal<T> implements FlushStep {

    /** 一轮刷库最多写多少批（防止生产者持续追加时这一轮永远不结束）。 */
    private static final int MAX_BATCHES_PER_FLUSH = 10;

    private final String table;

    private final JournalSink<T> sink;

    private final JournalCodec<T> codec;

    private final int capacity;

    private final int batchSize;

    private final ArrayBlockingQueue<T> queue;

    /** 上一轮写失败的行：只由刷库线程访问，但计数要跨线程可见。 */
    private final ArrayDeque<T> retry = new ArrayDeque<>();

    private final AtomicInteger retryCount = new AtomicInteger();

    private final Outbox<T> outbox;

    private final AtomicLong dropped = new AtomicLong();

    /** 串行化 FlushRegistry 周期刷与切主按单元刷（两者可能来自不同线程）。 */
    private final java.util.concurrent.locks.ReentrantLock flushLock =
            new java.util.concurrent.locks.ReentrantLock();

    /** 「一批已经写进库」的回调（启动期设置一次）；用于让判重缓存丢掉已落库的命令 id。 */
    private volatile java.util.function.Consumer<List<T>> onFlushed;

    /**
     * @param table     表名（用于模式守卫与日志）
     * @param sink      批量写入口（必须幂等）
     * @param codec     行编解码（兜底与 outbox 用）
     * @param capacity  内存队列容量
     * @param batchSize 每批行数（不能大于容量）
     * @param outbox    本地溢出缓冲；{@code null} = 队列满时直接抛
     */
    public AppendOnlyJournal(String table, JournalSink<T> sink, JournalCodec<T> codec,
                             int capacity, int batchSize, Outbox<T> outbox) {
        if (table == null || table.isBlank()) {
            throw new IllegalArgumentException("表名不能为空");
        }
        this.table = table;
        WriteModeGuard.require(table, WriteMode.APPEND_ONLY);
        this.sink = Objects.requireNonNull(sink, "sink 不能为 null");
        this.codec = Objects.requireNonNull(codec, "codec 不能为 null");
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity 必须为正：" + capacity);
        }
        if (batchSize <= 0 || batchSize > capacity) {
            throw new IllegalArgumentException("batchSize 必须在 1.." + capacity + " 之间：" + batchSize);
        }
        this.capacity = capacity;
        this.batchSize = batchSize;
        this.queue = new ArrayBlockingQueue<>(capacity);
        this.outbox = outbox;
    }

    /**
     * 追加一行。
     *
     * @param row 行
     * @throws JournalOverflowException 内存队列与 outbox 都写不进去
     */
    public void append(T row) {
        Objects.requireNonNull(row, "row 不能为 null");
        if (queue.offer(row)) {
            return;
        }
        if (outbox != null && outbox.append(row)) {
            return;
        }
        dropped.incrementAndGet();
        throw new JournalOverflowException(table, capacity, outbox != null);
    }

    /**
     * 设置「一批已写进库」的回调（启动期设置一次，之后不要改）。
     *
     * <p>用途：判重缓存只保留「还没落库」的命令 id，落库之后就可以丢掉 ——
     * 丢了以后 {@code find} 会去库里查。没有这个回调，缓存只能按时间淘汰，
     * 而「库不可用很久」时按时间淘汰会让仍在队列里的命令失去判重依据。
     *
     * <p>回调在刷库线程上、<b>写库成功之后</b>调用；它抛异常会让本轮算失败
     * （行已经写进去了，重试幂等，不会重复记账）。
     *
     * @param listener 回调；{@code null} = 不通知
     */
    public void onFlushed(java.util.function.Consumer<List<T>> listener) {
        this.onFlushed = listener;
    }

    /**
     * 刷一次：先回放 outbox 里更早的段，再写内存队列。
     *
     * <p>outbox 在前是因为它装的是「队列曾经满掉时溢出的行」，比内存里的更早。
     * 行之间是独立事实，顺序其实不影响正确性；但按时间回放更容易对照日志。
     */
    @Override
    public FlushTarget.FlushOutcome flush() {
        flushLock.lock();
        try {
            int written = 0;
            if (outbox != null) {
                written += outbox.drain(batchSize, batch -> {
                    sink.write(batch);
                    notifyFlushed(batch);
                });
            }
            int batches = 0;
            while (batches < MAX_BATCHES_PER_FLUSH) {
                List<T> batch = drainBatch();
                if (batch.isEmpty()) {
                    break;
                }
                try {
                    sink.write(batch);
                } catch (RuntimeException e) {
                    // 整批放回重试队列：下一轮先写它们，顺序与内容都不丢。
                    retry.addAll(batch);
                    retryCount.addAndGet(batch.size());
                    throw e;
                }
                notifyFlushed(batch);
                written += batch.size();
                batches++;
            }
            String detail = "table=" + table + " outbox="
                    + (outbox == null ? "off" : outbox.segments() + "段");
            return new FlushTarget.FlushOutcome(written, detail);
        } finally {
            flushLock.unlock();
        }
    }

    /**
     * 只刷满足过滤条件的行（按单元排空用：只落该单元用户的行，其他行留在队列/重试队列）。
     *
     * <p>outbox 是已经落盘的溢出兜底，无法按行过滤，仍按原语义整体回放；
     * 内存里的重试队列与队列按过滤条件挑出匹配行，不匹配的留在原队列，下一轮常规刷继续处理。
     * 写失败时把本批及后续匹配行放回重试队列（下一轮按顺序重试，不丢行）。
     */
    public FlushTarget.FlushOutcome flushWhere(java.util.function.Predicate<T> filter) {
        Objects.requireNonNull(filter, "filter 不能为 null");
        flushLock.lock();
        try {
            int written = 0;
            if (outbox != null) {
                written += outbox.drain(batchSize, batch -> {
                    sink.write(batch);
                    notifyFlushed(batch);
                });
            }
            List<T> matching = new ArrayList<>();
            List<T> keepRetry = new ArrayList<>();
            while (!retry.isEmpty()) {
                T row = retry.pollFirst();
                if (filter.test(row)) {
                    matching.add(row);
                } else {
                    keepRetry.add(row);
                }
            }
            retry.addAll(keepRetry);
            retryCount.set(keepRetry.size());
            int queued = queue.size();
            for (int i = 0; i < queued; i++) {
                T row = queue.poll();
                if (row == null) {
                    break;
                }
                if (filter.test(row)) {
                    matching.add(row);
                } else if (!queue.offer(row)) {
                    // 理论上有容量（刚腾出）；兜底放回重试队列，避免丢行。
                    retry.addLast(row);
                    retryCount.incrementAndGet();
                }
            }
            for (int start = 0; start < matching.size(); start += batchSize) {
                List<T> batch = new ArrayList<>(matching.subList(start,
                        Math.min(start + batchSize, matching.size())));
                try {
                    sink.write(batch);
                } catch (RuntimeException e) {
                    for (int i = start; i < matching.size(); i++) {
                        retry.addLast(matching.get(i));
                        retryCount.incrementAndGet();
                    }
                    throw e;
                }
                notifyFlushed(batch);
                written += batch.size();
            }
            return new FlushTarget.FlushOutcome(written, "table=" + table + " unitFiltered");
        } finally {
            flushLock.unlock();
        }
    }

    @Override
    public int pendingCount() {
        long total = (long) retryCount.get() + queue.size()
                + (outbox == null ? 0L : outbox.pendingRows());
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    /**
     * 待落库内容（内存部分）。
     *
     * <p><b>不含 outbox</b>：outbox 已经落盘，关服兜底不需要把它再写一遍；
     * 它由下一次刷库自动回放。
     */
    @Override
    public List<Map<String, Object>> snapshotPending() {
        List<Map<String, Object>> entries = new ArrayList<>(retryCount.get() + queue.size());
        for (T row : retry) {
            entries.add(codec.encode(row));
        }
        for (T row : queue) {
            entries.add(codec.encode(row));
        }
        return entries;
    }

    @Override
    public int restorePending(List<Map<String, Object>> entries) {
        if (entries == null || entries.isEmpty()) {
            return 0;
        }
        int restored = 0;
        for (Map<String, Object> entry : entries) {
            append(codec.decode(entry));
            restored++;
        }
        return restored;
    }

    /** 因为队列与 outbox 都满而被拒绝的行数（应当为 0；非 0 说明磁盘也出问题了）。 */
    public long droppedCount() {
        return dropped.get();
    }

    /** 表名。 */
    public String table() {
        return table;
    }

    private List<T> drainBatch() {
        List<T> batch = new ArrayList<>(batchSize);
        while (batch.size() < batchSize && !retry.isEmpty()) {
            batch.add(retry.pollFirst());
            retryCount.decrementAndGet();
        }
        if (batch.size() < batchSize) {
            queue.drainTo(batch, batchSize - batch.size());
        }
        return batch;
    }

    private void notifyFlushed(List<T> batch) {
        java.util.function.Consumer<List<T>> listener = onFlushed;
        if (listener != null) {
            listener.accept(batch);
        }
    }
}
