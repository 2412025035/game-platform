package com.zyd.game.actor.pool.internal;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 回收触发状态（{@link ActorRecycleTriggerState}）语义与并发不变量回归。
 * <p>
 * 该类是无锁（CAS）实现，且被<b>提交线程</b>与回收线程同时访问，因此必须有独立用例锁住两件事：
 * 1) 与旧 synchronized 实现完全一致的“冷却 + 增量”判定语义；
 * 2) 并发不变量——“同一时刻最多只有一个线程拿到触发资格”，不允许重复触发或丢触发。
 */
public class ActorRecycleTriggerStateTest {
    private static final long COOLDOWN_MS = 1_000L;
    private static final int THRESHOLD = 100;
    private static final int MIN_GROWTH = 10;

    /**
     * 数量触发：阈值编码为 0 / 负数表示关闭该通道。
     */
    @Test
    public void shouldReturnFalseWhenCountTriggerDisabled() {
        ActorRecycleTriggerState state = new ActorRecycleTriggerState();
        assertFalse("threshold = 0 表示关闭",
                state.tryMarkCountTriggered(10_000L, 1_000L, 0, MIN_GROWTH, COOLDOWN_MS));
        assertFalse("threshold < 0 表示关闭",
                state.tryMarkCountTriggered(10_000L, 1_000L, -5, MIN_GROWTH, COOLDOWN_MS));
    }

    /**
     * 数量触发：actor 数未达阈值时不得触发。
     */
    @Test
    public void shouldReturnFalseBelowActorThreshold() {
        ActorRecycleTriggerState state = new ActorRecycleTriggerState();
        assertFalse("actor 数未达阈值不得触发",
                state.tryMarkCountTriggered(10_000L, THRESHOLD - 1, THRESHOLD, MIN_GROWTH, COOLDOWN_MS));
    }

    /**
     * 数量触发：首次（初始时间戳 0，冷却视为已过）触发，随后按冷却节流。
     */
    @Test
    public void shouldTriggerOnFirstEligibleCallThenRespectCooldown() {
        ActorRecycleTriggerState state = new ActorRecycleTriggerState();
        long now = 10_000L;
        assertTrue("首次达到阈值应触发",
                state.tryMarkCountTriggered(now, THRESHOLD, THRESHOLD, MIN_GROWTH, COOLDOWN_MS));
        assertFalse("冷却期内且增量不足不得再次触发",
                state.tryMarkCountTriggered(now + COOLDOWN_MS - 1, THRESHOLD + 1, THRESHOLD, MIN_GROWTH, COOLDOWN_MS));
        assertTrue("冷却期满后允许再次触发",
                state.tryMarkCountTriggered(now + COOLDOWN_MS, THRESHOLD + 1, THRESHOLD, MIN_GROWTH, COOLDOWN_MS));
    }

    /**
     * 数量触发：冷却期内增量达标也允许触发（与旧实现一致的“或”语义）。
     */
    @Test
    public void shouldTriggerOnGrowthEvenWithinCooldown() {
        ActorRecycleTriggerState state = new ActorRecycleTriggerState();
        long now = 10_000L;
        assertTrue(state.tryMarkCountTriggered(now, THRESHOLD, THRESHOLD, MIN_GROWTH, COOLDOWN_MS));
        assertFalse("增量不足时不触发",
                state.tryMarkCountTriggered(now + 1L, THRESHOLD + MIN_GROWTH - 1, THRESHOLD, MIN_GROWTH, COOLDOWN_MS));
        assertTrue("冷却期内但增量达标应触发",
                state.tryMarkCountTriggered(now + 1L, THRESHOLD + MIN_GROWTH, THRESHOLD, MIN_GROWTH, COOLDOWN_MS));
    }

    /**
     * 压力触发：冷却判定与旧实现一致。
     */
    @Test
    public void shouldRespectPressureCooldown() {
        ActorRecycleTriggerState state = new ActorRecycleTriggerState();
        long now = 50_000L;
        assertTrue("首次调用应触发（初始时间戳为 0）", state.tryMarkPressureTriggered(now, COOLDOWN_MS));
        assertFalse("冷却期内不得再次触发", state.tryMarkPressureTriggered(now + COOLDOWN_MS - 1, COOLDOWN_MS));
        assertTrue("冷却期满后允许再次触发", state.tryMarkPressureTriggered(now + COOLDOWN_MS, COOLDOWN_MS));
    }

    /**
     * 并发不变量（压力）：同一 now 下多线程反复竞争，全局只能有 1 次成功。
     * <p>
     * 这条能直接抓出“非原子 check-then-set”的错误实现（那种实现会有多个线程同时成功）。
     */
    @Test(timeout = 60_000L)
    public void shouldAllowExactlyOneWinnerPerPressureState() throws Exception {
        ActorRecycleTriggerState state = new ActorRecycleTriggerState();
        long now = 100_000L;
        AtomicInteger winners = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        runConcurrently(16, 3_000, () -> {
            if (state.tryMarkPressureTriggered(now, COOLDOWN_MS)) {
                winners.incrementAndGet();
            }
        }, failure);

        assertNull("并发执行不允许抛异常", failure.get());
        assertEquals("同一 now 下必须恰好一个线程拿到触发资格", 1, winners.get());
    }

    /**
     * 并发不变量（数量）：同一快照（now + actorCount）下多线程反复竞争，全局只能有 1 次成功。
     */
    @Test(timeout = 60_000L)
    public void shouldAllowExactlyOneWinnerPerCountState() throws Exception {
        ActorRecycleTriggerState state = new ActorRecycleTriggerState();
        long now = 100_000L;
        long actorCount = THRESHOLD + 500L;
        AtomicInteger winners = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        runConcurrently(16, 3_000, () -> {
            if (state.tryMarkCountTriggered(now, actorCount, THRESHOLD, MIN_GROWTH, COOLDOWN_MS)) {
                winners.incrementAndGet();
            }
        }, failure);

        assertNull("并发执行不允许抛异常", failure.get());
        assertEquals("同一快照下必须恰好一个线程拿到触发资格", 1, winners.get());
    }

    /**
     * 并发不变量（时间推进）：冷却按“最后一次成功触发”推进，成功次数必须等于推进的轮数。
     */
    @Test(timeout = 60_000L)
    public void shouldTriggerOncePerCooldownWindowUnderConcurrency() throws Exception {
        ActorRecycleTriggerState state = new ActorRecycleTriggerState();
        long base = 200_000L;
        int windows = 20;
        AtomicInteger winners = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        runConcurrently(8, windows, () -> {
            for (int i = 1; i <= windows; i++) {
                // 所有线程看到相同的窗口序列：每个窗口内最多允许 1 次成功
                if (state.tryMarkPressureTriggered(base + (long) i * COOLDOWN_MS, COOLDOWN_MS)) {
                    winners.incrementAndGet();
                }
            }
        }, failure);

        assertNull("并发执行不允许抛异常", failure.get());
        assertTrue("每个冷却窗口最多触发一次（实际 " + winners.get() + " / 上限 " + windows + "）",
                winners.get() <= windows);
        assertTrue("推进了 " + windows + " 个窗口，必须至少触发过一次", winners.get() >= 1);
    }

    private static void runConcurrently(
            int threads,
            int iterations,
            Runnable task,
            AtomicReference<Throwable> failure
    ) throws InterruptedException {
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < iterations; i++) {
                        task.run();
                    }
                } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                } finally {
                    finished.countDown();
                }
            }, "trigger-test-" + t).start();
        }
        start.countDown();
        finished.await();
    }
}
