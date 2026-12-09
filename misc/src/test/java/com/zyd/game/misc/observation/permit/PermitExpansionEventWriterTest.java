package com.zyd.game.misc.observation.permit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * <b>扩容事实写入器的四条判据</b>：不阻塞生产、不丢已接受的、失败重试且保序、关闭时写完。
 *
 * <h2>为什么每条都要单独钉</h2>
 * 这个类是「观测数据的最后一公里」，它的失效方式全是<b>静默</b>的：
 * <ul>
 *   <li>在 {@code append} 里做同步写库 → 上报线程被库拖住，表现为「观测整体停摆」，不报错；</li>
 *   <li>队列满时阻塞而不是丢弃 → 把背压传染给调度侧；</li>
 *   <li>失败后只计数不重试 → GM 看到的扩容记录中间缺一段，看起来像「那段时间没扩容」；</li>
 *   <li>重试时把新行插到旧行前面 → 时间线颠倒（96->144 出现在 64->96 之前）；</li>
 *   <li>{@code close()} 直接丢队列 → 关服前最后几次扩容永远看不到。</li>
 * </ul>
 * 所以下面五条各自对应其中一个失效方向。
 */
public class PermitExpansionEventWriterTest {

    private static final long WAIT_SECONDS = 10L;

    @Test
    public void writesAcceptedEventsInOrder() throws Exception {
        RecordingStore store = new RecordingStore();
        PermitExpansionEventWriter writer = new PermitExpansionEventWriter(store, 64, 8, 10L, 3_000L);
        try {
            for (int i = 1; i <= 20; i++) {
                writer.append(event(i));
            }
            awaitWritten(writer, 20);
            assertEquals("按写入顺序落库", sequence(store.written), sequence(events(1, 20)));
            assertEquals("没有丢弃", 0L, writer.dropped());
        } finally {
            writer.close();
        }
    }

    /** 写库失败要重试，且重试的行必须排在新行之前（时间线不能颠倒）。 */
    @Test
    public void retriesFailedBatchBeforeNewerEvents() throws Exception {
        RecordingStore store = new RecordingStore();
        store.failNext.set(1);
        PermitExpansionEventWriter writer = new PermitExpansionEventWriter(store, 64, 4, 10L, 3_000L);
        try {
            writer.append(event(1));
            // 等第一批真的失败（失败计数归零说明已经试过一次）
            awaitCondition(() -> store.failNext.get() == 0, "第一批从未尝试");
            writer.append(event(2));
            writer.append(event(3));
            awaitWritten(writer, 3);
            assertEquals("失败那批不能被丢掉，且必须排在新行之前",
                    sequence(events(1, 3)), sequence(store.written));
        } finally {
            writer.close();
        }
    }

    /**
     * 队列满：{@code append} 必须立即返回（不阻塞），并计入丢弃。
     * 用一个卡住第一批的 store 制造「写不进去」的稳态。
     */
    @Test
    public void neverBlocksProducerAndCountsDropsWhenQueueIsFull() throws Exception {
        BlockingStore store = new BlockingStore();
        // 容量 4：第一批被卡住时最多再排 4 条，第 6 条起必然被丢。
        PermitExpansionEventWriter writer = new PermitExpansionEventWriter(store, 4, 1, 10L, 3_000L);
        try {
            // 让刷库线程先取走一条并卡在写库里（这样它不会再消费队列）。
            writer.append(event(1));
            assertTrue("刷库线程没进到写库调用", store.entered.await(WAIT_SECONDS, TimeUnit.SECONDS));

            long beginNs = System.nanoTime();
            for (int i = 2; i <= 20; i++) {
                writer.append(event(i));
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - beginNs);
            assertTrue("append 必须立即返回（实际耗时 " + elapsedMs + "ms）："
                    + "阻塞生产会把背压传染给周期上报线程", elapsedMs < 2_000L);
            assertTrue("队列满时必须计入丢弃（dropped=" + writer.dropped() + "）", writer.dropped() > 0L);

            store.release.countDown();
            // 写库恢复后，已接受的那些必须全部落库（一条都不能少）。
            awaitCondition(() -> writer.written() + writer.dropped() >= 20,
                    "已接受的行没有写完：written=" + writer.written() + ", dropped=" + writer.dropped());
            assertEquals("已接受 + 丢弃 = 提交总数", 20L, writer.written() + writer.dropped());
        } finally {
            store.release.countDown();
            writer.close();
        }
    }

    /** 关闭时要把「已接受但还没写」的写完，而不是直接丢掉。 */
    @Test
    public void closeFlushesWhatWasAccepted() throws Exception {
        RecordingStore store = new RecordingStore();
        // 刷库间隔给足，确保 close 之前一条都还没写 —— 这样「close 写完」才有判别力。
        PermitExpansionEventWriter writer = new PermitExpansionEventWriter(store, 64, 8, 60_000L, 3_000L);
        for (int i = 1; i <= 5; i++) {
            writer.append(event(i));
        }
        writer.close();
        assertEquals("关闭时必须把已入队的写完", 5, store.written.size());
        assertEquals("关闭路径不该丢", 0L, writer.dropped());
    }

    @Test
    public void rejectsIllegalConfiguration() {
        RecordingStore store = new RecordingStore();
        assertRejected(() -> new PermitExpansionEventWriter(store, 0, 1, 10L, 100L), "capacity=0");
        assertRejected(() -> new PermitExpansionEventWriter(store, 4, 5, 10L, 100L), "batchSize > capacity");
        assertRejected(() -> new PermitExpansionEventWriter(store, 4, 1, 0L, 100L), "flushInterval=0");
        assertRejected(() -> new PermitExpansionEventWriter(store, 4, 1, 10L, 0L), "closeTimeout=0");
    }

    private static void awaitWritten(PermitExpansionEventWriter writer, long expected) throws Exception {
        awaitCondition(() -> writer.written() >= expected,
                "等待落库超时：written=" + writer.written() + "，期望 " + expected
                        + "，dropped=" + writer.dropped());
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition, String message)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(5L);
        }
        fail(message);
    }

    private static void assertRejected(Runnable action, String why) {
        try {
            action.run();
            fail("必须拒绝：" + why);
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
        }
    }

    private static PermitExpansionEvent event(int seq) {
        return new PermitExpansionEvent(1_700_000_000_000L + seq, "node-1", "sworn_team", "SWORN",
                64 * seq, 96 * seq, seq, 512);
    }

    private static List<PermitExpansionEvent> events(int from, int to) {
        List<PermitExpansionEvent> list = new ArrayList<>();
        for (int i = from; i <= to; i++) {
            list.add(event(i));
        }
        return list;
    }

    private static List<String> sequence(List<PermitExpansionEvent> events) {
        List<String> result = new ArrayList<>(events.size());
        for (PermitExpansionEvent event : events) {
            result.add(event.summary());
        }
        return result;
    }

    /** 记录每次成功写入的行，并可选地让前 N 批失败。 */
    private static final class RecordingStore implements PermitExpansionEventStore {

        private final List<PermitExpansionEvent> written = Collections.synchronizedList(new ArrayList<>());

        private final AtomicInteger failNext = new AtomicInteger();

        @Override
        public void insertBatch(List<PermitExpansionEvent> events) {
            if (failNext.getAndUpdate(v -> v > 0 ? v - 1 : 0) > 0) {
                throw new IllegalStateException("模拟写库失败");
            }
            written.addAll(events);
        }
    }

    /** 第一批写库卡住（用闩放行），用来制造「队列会满」的稳态。 */
    private static final class BlockingStore implements PermitExpansionEventStore {

        private final CountDownLatch entered = new CountDownLatch(1);

        private final CountDownLatch release = new CountDownLatch(1);

        private final List<PermitExpansionEvent> written = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void insertBatch(List<PermitExpansionEvent> events) {
            entered.countDown();
            try {
                release.await(WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            written.addAll(events);
        }
    }
}
