package com.zyd.game.misc.id;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

/**
 * {@link LocalIdGenerator} 的语义：<b>唯一、递增、时钟回拨仍唯一</b>。
 *
 * <h2>为什么这几条必须测</h2>
 * 发号器错了不会当场报错，只会表现为「两行互相覆盖」（主键冲突）或者「排序乱掉」。
 * 它的三个坑都在边界上：同一毫秒内并发、序列号用尽、时钟回拨。
 */
public class LocalIdGeneratorTest {

    /** 固定时钟（用例自己推进），便于构造「同一毫秒内大量发号」。 */
    private static java.util.function.LongSupplier clock(AtomicLong value) {
        return value::get;
    }

    @Test
    public void idsArePositiveAndIncreasing() {
        AtomicLong now = new AtomicLong(LocalIdGenerator.EPOCH_MS + 1_000L);
        LocalIdGenerator generator = new LocalIdGenerator(1L, clock(now));

        long previous = 0L;
        for (int i = 0; i < 1_000; i++) {
            long next = generator.next();
            assertTrue("Id 必须为正：" + next, next > 0);
            assertTrue("同毫秒内必须递增：" + previous + " -> " + next, next > previous);
            previous = next;
        }
    }

    @Test
    public void sameMillisecondGetsDistinctIds() {
        AtomicLong now = new AtomicLong(LocalIdGenerator.EPOCH_MS + 5_000L);
        LocalIdGenerator generator = new LocalIdGenerator(2L, clock(now));

        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < 4_000; i++) {
            assertTrue("同一毫秒内不能撞号", seen.add(generator.next()));
        }
    }

    @Test
    public void differentNodesNeverCollide() {
        // 节点号存在的唯一理由就是这条：两个进程同一毫秒各发一个，也必须不同。
        AtomicLong nowA = new AtomicLong(LocalIdGenerator.EPOCH_MS + 7_000L);
        AtomicLong nowB = new AtomicLong(LocalIdGenerator.EPOCH_MS + 7_000L);
        LocalIdGenerator a = new LocalIdGenerator(1L, clock(nowA));
        LocalIdGenerator b = new LocalIdGenerator(2L, clock(nowB));

        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < 1_000; i++) {
            assertTrue("节点 1 的号不能与已发出的重复", seen.add(a.next()));
            assertTrue("节点 2 的号不能与节点 1 的重复", seen.add(b.next()));
        }
    }

    @Test
    public void clockRollbackKeepsIdsUniqueAndIncreasing() {
        AtomicLong now = new AtomicLong(LocalIdGenerator.EPOCH_MS + 10_000L);
        LocalIdGenerator generator = new LocalIdGenerator(3L, clock(now));

        long before = generator.next();
        now.addAndGet(-5_000L);   // 时钟回拨 5 秒
        long after = generator.next();

        assertTrue("回拨后仍必须递增（否则主键会撞）：" + before + " -> " + after, after > before);
    }

    @Test
    public void concurrentGenerationNeverDuplicates() throws Exception {
        AtomicLong now = new AtomicLong(LocalIdGenerator.EPOCH_MS + 20_000L);
        LocalIdGenerator generator = new LocalIdGenerator(4L, clock(now));

        int threads = 8;
        int perThread = 500;
        Set<Long> all = ConcurrentHashMap.newKeySet();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        List<Thread> workers = new ArrayList<>();
        for (int index = 0; index < threads; index++) {
            Thread worker = new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        all.add(generator.next());
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }, "id-" + index);
            worker.start();
            workers.add(worker);
        }
        start.countDown();
        done.await();

        assertEquals("并发发号不能撞号：应恰好 8×500 个不同 Id", threads * perThread, all.size());
    }

    @Test
    public void clockAdvanceUnderConcurrencyNeverDuplicates() throws Exception {
        // 固定时钟只压「同毫秒内」，压不到「推进毫秒」那一步；而 2026-12-02 修掉的缺陷
        // 正好在推进处：旧实现先 CAS 时间戳、再 set(0) 清序列号，两步之间别的线程可能已
        // 领走新毫秒的序列号 1，随后那次清 0 把它抹掉，于是序列号 1 被发出两次。
        // 这里让时钟每 50 次取号推进 1 ms，把那个窗口反复打开。
        AtomicLong base = new AtomicLong(LocalIdGenerator.EPOCH_MS + 100_000L);
        AtomicLong calls = new AtomicLong();
        LocalIdGenerator generator = new LocalIdGenerator(6L, () -> {
            if (calls.incrementAndGet() % 50 == 0) {
                base.incrementAndGet();
            }
            return base.get();
        });

        int threads = 8;
        int perThread = 2_000;
        Set<Long> all = ConcurrentHashMap.newKeySet();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int index = 0; index < threads; index++) {
            Thread worker = new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        all.add(generator.next());
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }, "id-tick-" + index);
            worker.start();
        }
        start.countDown();
        done.await();

        assertEquals("毫秒推进与并发发号交错时也不能撞号", threads * perThread, all.size());
    }

    @Test
    public void clockBeforeEpochFailsLoudly() {
        // 时钟早于 2024-01-01 时会算出负数 Id。必须在发号处就指名原因，
        // 而不是让下游以「mailId 必须为正」这种最难归因的方式失败。
        AtomicLong now = new AtomicLong(LocalIdGenerator.EPOCH_MS - 1L);
        LocalIdGenerator generator = new LocalIdGenerator(5L, clock(now));

        IllegalStateException error = assertThrows(IllegalStateException.class, generator::next);
        assertTrue("消息要指向「系统时钟」这个真实原因：" + error.getMessage(),
                error.getMessage().contains("系统时钟"));
    }

    @Test
    public void nodeIdMustBeInRange() {
        assertThrows(IllegalArgumentException.class, () -> new LocalIdGenerator(-1L));
        assertThrows(IllegalArgumentException.class, () -> new LocalIdGenerator(1_024L));
        new LocalIdGenerator(0L);
        new LocalIdGenerator(1_023L);
    }
}
