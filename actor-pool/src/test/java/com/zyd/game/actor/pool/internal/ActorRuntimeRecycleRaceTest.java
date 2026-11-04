package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorMessage;

import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 回收线程与提交线程并发时的正确性回归。
 * <p>
 * 核心不变量：任意时刻同一 actor 最多只有 1 条消息在执行（串行语义），且提交的消息不丢失、不报错。
 * <p>
 * 历史缺陷：回收线程“先判定可回收、再从映射摘除”，提交线程若在这两步之间取到旧邮箱引用，
 * 消息会落进已被摘除的邮箱；随后新建的邮箱与旧邮箱会并行执行同一 actor 的消息。
 */
public class ActorRuntimeRecycleRaceTest {
    private static final int ACTOR_COUNT = 16;
    private static final int WORKER_THREADS = 8;
    private static final int MESSAGES_PER_THREAD = 400;
    private static final long EXPECTED_MESSAGES = (long) WORKER_THREADS * MESSAGES_PER_THREAD;

    private ActorRuntime runtime;

    @After
    public void tearDown() {
        ActorRuntimeTestSupport.shutdownQuietly(runtime);
        runtime = null;
    }

    /**
     * 回收线程以极高频率摘除空闲邮箱，同时多线程持续提交：
     * 所有消息都必须执行、不允许提交失败、不允许同一 actor 并发执行。
     */
    @Test(timeout = 180_000L)
    public void shouldKeepPerActorSerialUnderAggressiveRecycle() throws Exception {
        runtime = ActorRuntimeTestSupport.newInMemoryRuntime(8, 64, 256, 1024);
        runtime.setMailboxConfigResolver(ActorRuntimeTestSupport.idleRecyclableResolver());

        AtomicInteger[] inFlight = new AtomicInteger[ACTOR_COUNT];
        AtomicLong[] executed = new AtomicLong[ACTOR_COUNT];
        AtomicBoolean overlap = new AtomicBoolean(false);
        for (int i = 0; i < ACTOR_COUNT; i++) {
            inFlight[i] = new AtomicInteger();
            executed[i] = new AtomicLong();
        }

        AtomicBoolean stopRecycler = new AtomicBoolean(false);
        Thread recycler = startRecycler(stopRecycler, overlap);
        Queue<CompletableFuture<Void>> futures;
        try {
            futures = submitInParallel(inFlight, executed, overlap);
        } finally {
            stopRecycler.set(true);
            recycler.join(5_000L);
        }

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (sum(executed) < EXPECTED_MESSAGES && System.nanoTime() < deadline) {
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(5L);
        }

        long exceptional = futures.stream().filter(CompletableFuture::isCompletedExceptionally).count();
        assertEquals("消息不允许丢失（提交多少就必须执行多少）", EXPECTED_MESSAGES, sum(executed));
        assertEquals("不允许出现提交失败（邮箱刚被回收时应自动重试）", 0L, exceptional);
        assertFalse("同一 actor 不允许出现两个邮箱并行执行", overlap.get());
    }

    /**
     * 精确重建竞态窗口：提交方已持有邮箱引用 -> 回收方摘除邮箱 -> 提交方继续用旧引用提交。
     * 旧引用提交必须被拒绝（返回 null），否则会与新建邮箱并行执行。
     */
    @Test(timeout = 60_000L)
    public void shouldRefuseSubmitOnRetiredMailbox() throws Exception {
        runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 64, 256, 1024);
        runtime.setMailboxConfigResolver(ActorRuntimeTestSupport.idleRecyclableResolver());

        String actorId = "racewindow:test:1";
        AtomicInteger inFlight = new AtomicInteger();
        AtomicBoolean overlap = new AtomicBoolean(false);

        // 预热：建立邮箱并让它回到空闲态，满足空闲回收条件。
        runtime.submit(actorId, trackedMessage(inFlight, overlap, 1L))
                .get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        ActorRuntimeTestSupport.sleepMillisUninterruptibly(20L);

        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        Object staleMailbox = mailboxes.get(actorId);
        assertNotNull("预热后邮箱应存在于映射中", staleMailbox);

        // 1) 回收方摘除邮箱（此刻提交方已持有旧引用）。
        assertTrue("空闲邮箱应可被回收", ActorRuntimeTestSupport.recycleIfEligible(runtime, actorId, staleMailbox));
        assertFalse("回收后映射中不应再存在该 actorId", mailboxes.containsKey(actorId));

        // 2) 提交方使用旧引用继续提交：必须被拒绝。
        Object staleResult = ActorRuntimeTestSupport.submitViaMailbox(staleMailbox, trackedMessage(inFlight, overlap, 300L));
        assertNull("已退休邮箱必须拒绝提交，否则会与新建邮箱并行执行同一 actor", staleResult);

        // 3) 新邮箱正常受理，并且不得与旧邮箱并发执行。
        CompletableFuture<Void> fresh = runtime.submit(actorId, trackedMessage(inFlight, overlap, 300L));
        // 异常完成会在这里抛出，等价于“必须正常受理并执行完成”。
        fresh.get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        ActorRuntimeTestSupport.sleepMillisUninterruptibly(400L);
        assertFalse("同一 actor 不允许两个邮箱并行执行", overlap.get());
        assertEquals("在途计数必须归零", 0, inFlight.get());
    }

    /**
     * 启动回收线程：对映射中每个邮箱持续驱动回收判定，最大化与提交路径的交错概率。
     */
    private Thread startRecycler(AtomicBoolean stopRecycler, AtomicBoolean overlap) {
        Thread recycler = new Thread(() -> {
            while (!stopRecycler.get()) {
                try {
                    Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
                    for (Map.Entry<String, Object> entry : mailboxes.entrySet()) {
                        ActorRuntimeTestSupport.recycleIfEligible(runtime, entry.getKey(), entry.getValue());
                    }
                } catch (RuntimeException e) {
                    // 反射调用异常视为测试失败信号。
                    overlap.set(true);
                    throw e;
                }
                Thread.onSpinWait();
            }
        }, "test-recycler");
        recycler.setDaemon(true);
        recycler.start();
        return recycler;
    }

    /**
     * 多线程并发提交消息，并逐条校验同一 actor 的串行语义。
     */
    private Queue<CompletableFuture<Void>> submitInParallel(
            AtomicInteger[] inFlight,
            AtomicLong[] executed,
            AtomicBoolean overlap
    ) throws InterruptedException {
        CountDownLatch start = new CountDownLatch(1);
        // 用并发容器收集，避免在测试里引入任何锁语义。
        Queue<CompletableFuture<Void>> futures = new ConcurrentLinkedQueue<>();
        Thread[] workers = new Thread[WORKER_THREADS];
        for (int t = 0; t < WORKER_THREADS; t++) {
            workers[t] = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int n = 0; n < MESSAGES_PER_THREAD; n++) {
                    int actorIndex = n % ACTOR_COUNT;
                    futures.add(runtime.submit("race:test:" + actorIndex, (ActorMessage<Void>) () -> {
                        if (inFlight[actorIndex].incrementAndGet() != 1) {
                            overlap.set(true);
                        }
                        executed[actorIndex].incrementAndGet();
                        ActorRuntimeTestSupport.sleepMillisUninterruptibly(1L);
                        inFlight[actorIndex].decrementAndGet();
                        return null;
                    }));
                }
            }, "test-worker-" + t);
            workers[t].start();
        }
        start.countDown();
        for (Thread worker : workers) {
            worker.join(60_000L);
        }
        return futures;
    }

    /**
     * 构造一条会检测“同 actor 并发执行”的消息。
     */
    private static ActorMessage<Void> trackedMessage(AtomicInteger inFlight, AtomicBoolean overlap, long sleepMillis) {
        return () -> {
            if (inFlight.incrementAndGet() != 1) {
                overlap.set(true);
            }
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(sleepMillis);
            inFlight.decrementAndGet();
            return null;
        };
    }

    private static long sum(AtomicLong[] values) {
        long total = 0L;
        for (AtomicLong value : values) {
            total += value.get();
        }
        return total;
    }
}
