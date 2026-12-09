package com.zyd.game.misc.observation.permit;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * <b>扩容事实的异步批量写入器</b>：{@link #append} 入队即返回，由一条守护线程批量刷库。
 *
 * <h2>为什么必须异步（不能在上报线程里直接写库）</h2>
 * 调用方是 {@code ActorPermitExpansionListener}，而它被 {@code ModulePermitReporter} 的
 * <b>周期上报线程</b>同步调用。那个线程同时负责采集与打印所有模块的额度读数 ——
 * 一旦这里阻塞在数据库往返上，表现不是「这条扩容丢了」，而是<b>之后所有模块的观测一起停摆</b>，
 * 而且日志上看不出原因。所以写库必须挪到自己的线程上。
 *
 * <h2>队列满了怎么办：丢弃并计数，不阻塞</h2>
 * 扩容事实是观测数据，不是业务状态：丢几条的代价是「GM 少看到一条扩容记录」，
 * 而阻塞生产的代价是「上报线程停摆 + 上游 caller 被拖住」。两者不对称，所以这里选择丢弃。
 * 丢弃数由 {@link #dropped()} 累计并报给 {@code warnSink}（限流）——
 * 静默丢弃会让「扩容一直没落库」变成看不见的事故。
 * <b>不做本地磁盘 outbox</b>：那要引入编码、文件生命周期与回放顺序，而这条链路一条记录对应
 * 一次分钟级的扩容事件，为它维护一套落盘缓冲并不划算。
 *
 * <h2>失败语义：整批重试，顺序不变</h2>
 * 写库抛异常时那一批放回<b>待重试队列</b>（在内存队列之前消费），下一轮先重试它 ——
 * 这样既有上界（{@link #MAX_PENDING}）又不会乱序：后到的事件必须排在失败那批之后，
 * 否则 GM 看到的是一条「96->144」出现在「64->96」之前。
 * 待重试队列自身也满了（长时间写不进去）时丢弃最旧的并计数 —— 内存必须有上界。
 *
 * <p><b>日志边界</b>：本类<b>不打日志</b>（{@code misc} 不绑定日志实现，这是模块既有约定）。
 * 需要可见的告警走构造参数 {@code warnSink}，由组合根决定打 WARN 还是别的通道。
 *
 * <p><b>并发约定</b>：{@link #append} 可来自任意线程（队列线程安全）；刷库线程是唯一消费者，
 * 因此 {@code retry} 队列不需要锁。{@link #close()} 可从其它线程调用。
 *
 * <p><b>关闭语义</b>：{@code close()} 后不再接受新事件（计为丢弃），
 * 并尽量在超时内把已入队的事件写完；超时未写完则剩余部分计入 {@link #dropped()}。
 */
public final class PermitExpansionEventWriter implements AutoCloseable {

    /**
     * 默认队列容量。按「一次扩容一条、同一模块两次扩容至少隔一个上报周期」估算，
     * 2048 足够覆盖几十个模块连续数小时不落库的情况；再大只是让「库长期连不上」更晚暴露。
     */
    public static final int DEFAULT_CAPACITY = 2048;

    /** 默认每批行数。扩容事实很少，一批 200 已经能覆盖几乎全部场景。 */
    public static final int DEFAULT_BATCH_SIZE = 200;

    /** 默认刷库间隔。取 1 秒：比上报周期（默认 60 秒）密得多，等于「每次扩容后 1 秒内落库」。 */
    public static final long DEFAULT_FLUSH_INTERVAL_MS = 1_000L;

    /** 默认关闭超时：关服时最多等 5 秒把剩余行写完。 */
    public static final long DEFAULT_CLOSE_TIMEOUT_MS = 5_000L;

    /** 待重试队列的上界：等于入队容量，避免「库长期不可用」时内存无界增长。 */
    public static final int MAX_PENDING = DEFAULT_CAPACITY;

    /** 告警限流间隔：挡住「库连不上时每批都报一行」。 */
    private static final long WARN_INTERVAL_MS = 60_000L;

    private final PermitExpansionEventStore store;

    private final Consumer<String> warnSink;

    private final BlockingQueue<PermitExpansionEvent> queue;

    private final int batchSize;

    private final long flushIntervalMillis;

    private final long closeTimeoutMillis;

    /** 待重试的行：只由刷库线程访问。 */
    private final ArrayDeque<PermitExpansionEvent> retry = new ArrayDeque<>();

    /**
     * 待重试行数的无锁简读副本。{@code retry} 本身只由刷库线程改，
     * 但 {@link #pending()} 会被其它线程读（日志/关闭路径/用例），
     * 直接读 {@code ArrayDeque.size()} 是未同步读 —— 用一个计数器把这件事写成明确的约定。
     */
    private final AtomicInteger retryCount = new AtomicInteger();

    private final AtomicLong written = new AtomicLong();

    private final AtomicLong dropped = new AtomicLong();

    private final Thread worker;

    private volatile boolean closing;

    private volatile long lastWarnAtMillis;

    /** 刷库线程是否已退出（供 {@link #close()} 判定）。 */
    private volatile boolean terminated;

    /**
     * @param store               批量写入口
     * @param capacity            队列容量（{@code > 0}）
     * @param batchSize           每批行数（{@code 1..capacity}）
     * @param flushIntervalMillis 刷库轮询间隔（毫秒，{@code > 0}）
     * @param closeTimeoutMillis  {@link #close()} 等待写完的超时（毫秒，{@code > 0}）
     * @param warnSink            告警出口（在刷库线程上同步调用，<b>实现不得阻塞</b>）；
     *                            {@code null} 视为不打
     */
    public PermitExpansionEventWriter(
            PermitExpansionEventStore store,
            int capacity,
            int batchSize,
            long flushIntervalMillis,
            long closeTimeoutMillis,
            Consumer<String> warnSink
    ) {
        this.store = Objects.requireNonNull(store, "store 不能为 null");
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity 必须 > 0: " + capacity);
        }
        if (batchSize <= 0 || batchSize > capacity) {
            throw new IllegalArgumentException(
                    "batchSize 必须在 1..capacity 之间: batchSize=" + batchSize + ", capacity=" + capacity);
        }
        if (flushIntervalMillis <= 0) {
            throw new IllegalArgumentException("flushIntervalMillis 必须 > 0: " + flushIntervalMillis);
        }
        if (closeTimeoutMillis <= 0) {
            throw new IllegalArgumentException("closeTimeoutMillis 必须 > 0: " + closeTimeoutMillis);
        }
        this.queue = new ArrayBlockingQueue<>(capacity);
        this.batchSize = batchSize;
        this.flushIntervalMillis = flushIntervalMillis;
        this.closeTimeoutMillis = closeTimeoutMillis;
        this.warnSink = warnSink == null ? message -> { } : warnSink;
        this.worker = new Thread(this::run, "actor-permit-expansion-log");
        this.worker.setDaemon(true);
        this.worker.start();
    }

    /** 不带告警出口的便捷构造（用例路径）。 */
    public PermitExpansionEventWriter(
            PermitExpansionEventStore store,
            int capacity,
            int batchSize,
            long flushIntervalMillis,
            long closeTimeoutMillis
    ) {
        this(store, capacity, batchSize, flushIntervalMillis, closeTimeoutMillis, null);
    }

    /** 生产用默认参数。 */
    public static PermitExpansionEventWriter create(PermitExpansionEventStore store, Consumer<String> warnSink) {
        return new PermitExpansionEventWriter(store, DEFAULT_CAPACITY, DEFAULT_BATCH_SIZE,
                DEFAULT_FLUSH_INTERVAL_MS, DEFAULT_CLOSE_TIMEOUT_MS, warnSink);
    }

    /**
     * 追加一条扩容事实。<b>永不阻塞、永不抛异常</b>。
     *
     * @param event 事件；{@code null} 直接忽略
     */
    public void append(PermitExpansionEvent event) {
        if (event == null) {
            return;
        }
        if (closing) {
            dropped.incrementAndGet();
            return;
        }
        if (!queue.offer(event)) {
            dropped.incrementAndGet();
            warnThrottled("queue full");
        }
    }

    /** 已成功写库的行数。 */
    public long written() {
        return written.get();
    }

    /** 被丢弃的行数（队列满 / 关闭后追加 / 关闭超时未写完 / 待重试上界溢出）。 */
    public long dropped() {
        return dropped.get();
    }

    /** 当前在内存里等待写库的行数（含待重试）；只用于观测与用例。 */
    public int pending() {
        return queue.size() + retryCount.get();
    }

    /** 刷库线程是否已退出（用例用它判断「关闭完成」，生产不读）。 */
    public boolean terminated() {
        return terminated;
    }

    /**
     * 停止接收并尽量写完。可重复调用。
     *
     * <p>超时未写完的剩余行计入 {@link #dropped()} 并报给 {@code warnSink} ——
     * 「关服时丢了几条观测」必须可见，否则下次排查会以为扩容记录是连续的。
     */
    @Override
    public void close() {
        closing = true;
        long deadline = System.currentTimeMillis() + closeTimeoutMillis;
        try {
            while (!terminated && System.currentTimeMillis() < deadline) {
                // 叫醒可能正阻塞在 poll 上的刷库线程；它看到 closing 后会 drain 完再退出。
                worker.interrupt();
                worker.join(Math.min(200L, Math.max(1L, deadline - System.currentTimeMillis())));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (terminated) {
            return;
        }
        int left = pending();
        if (left > 0) {
            dropped.addAndGet(left);
            warnThrottled("close timed out, " + left + " events left");
        }
    }

    private void run() {
        try {
            while (true) {
                try {
                    PermitExpansionEvent head = queue.poll(flushIntervalMillis, TimeUnit.MILLISECONDS);
                    if (head != null) {
                        List<PermitExpansionEvent> batch = new ArrayList<>(batchSize);
                        batch.add(head);
                        queue.drainTo(batch, batchSize - 1);
                        flush(batch);
                    } else if (!retry.isEmpty()) {
                        // 队列空但有待重试：说明上一轮失败了，这里立刻再试一次，不必等新事件到达。
                        flush(List.of());
                    }
                } catch (InterruptedException e) {
                    if (closing) {
                        drainRemaining();
                        return;
                    }
                    // 非关闭期的打断按普通唤醒处理，清掉标志继续跑。
                    Thread.interrupted();
                }
                if (closing && queue.isEmpty() && retry.isEmpty()) {
                    return;
                }
            }
        } catch (Throwable t) {
            // 刷库线程不能因为一次意外异常就退出：它一退出，之后所有扩容事实都只进不出，
            // 直到队列满并开始丢弃 —— 而日志上只有第一次的堆栈。
            report("<PermitExpansionLog> flush worker died, pending=" + pending()
                    + ", error=" + t);
        } finally {
            terminated = true;
        }
    }

    /** 关闭路径：尽量把队列与待重试都写完，然后退出。 */
    private void drainRemaining() {
        try {
            while (!queue.isEmpty() || !retry.isEmpty()) {
                List<PermitExpansionEvent> batch = new ArrayList<>(batchSize);
                queue.drainTo(batch, batchSize);
                flush(batch);
            }
        } finally {
            terminated = true;
        }
    }

    /**
     * 写一批：先补上待重试的行（保证顺序），失败则整批回待重试。
     *
     * @param fromQueue 本次从内存队列取出的行（可能为空）
     */
    private void flush(List<PermitExpansionEvent> fromQueue) {
        if (retry.isEmpty() && fromQueue.isEmpty()) {
            return;
        }
        List<PermitExpansionEvent> batch = new ArrayList<>(retry.size() + fromQueue.size());
        batch.addAll(retry);
        retry.clear();
        retryCount.set(0);
        batch.addAll(fromQueue);
        try {
            store.insertBatch(batch);
            written.addAndGet(batch.size());
        } catch (Throwable t) {
            // 整批回待重试（顺序不变）。超过上界时丢最旧的：内存必须有界。
            for (PermitExpansionEvent event : batch) {
                if (retry.size() >= MAX_PENDING) {
                    retry.pollFirst();
                    dropped.incrementAndGet();
                }
                retry.addLast(event);
            }
            retryCount.set(retry.size());
            warnThrottled("store failure: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private void warnThrottled(String reason) {
        long now = System.currentTimeMillis();
        if (now - lastWarnAtMillis < WARN_INTERVAL_MS) {
            return;
        }
        lastWarnAtMillis = now;
        report("<PermitExpansionLog> events dropped (" + reason + "), droppedTotal=" + dropped.get()
                + ", pending=" + pending()
                + "（扩容事实是观测数据：丢弃不影响调度，但 GM 看到的扩容记录会缺）");
    }

    /** 告警出口本身出错不能影响刷库：吞掉并只保留计数。 */
    private void report(String message) {
        try {
            warnSink.accept(message);
        } catch (Throwable ignored) {
            // 有意吞掉：warnSink 是调用方代码，它抛异常不该打断落库。
        }
    }
}
