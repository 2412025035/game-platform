package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorRuntimeMonitor;
import com.zyd.game.actor.pool.ActorLane;
import com.zyd.game.actor.pool.ActorRuntimeStats;
import com.zyd.game.actor.pool.ActorTask;
import com.zyd.game.actor.pool.ActorTypeEntry;

import org.junit.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 第五轮维护性/可观测性回归：
 * <ul>
 *   <li>自适应扫描批量（F4）：批量必须随 actor 数与扫描周期放大，保证"全量一轮"有时长上界；</li>
 *   <li>运行态快照（F7）：{@link ActorRuntimeMonitor} 必须能读到邮箱数与背压计数。</li>
 * </ul>
 */
public class ActorRuntimeMaintenanceTest {
    /** 自适应批量的换算基准，与 {@link ActorRuntimeDefaults#RECYCLE_SCAN_TARGET_FULL_PASS_MS} 同源。 */
    private static final long TARGET_FULL_PASS_MS = ActorRuntimeDefaults.RECYCLE_SCAN_TARGET_FULL_PASS_MS;

    /**
     * actor 数不超过批量下限时不必细分：批量收敛到 actor 数本身（而不是硬用下限），
     * 否则"本轮扫了多少"的语义会失真。
     */
    @Test(timeout = 10_000L)
    public void shouldNotSweepMoreThanActorCount() {
        int configured = ActorRuntimeDefaults.RECYCLE_SCAN_BATCH_SIZE;

        assertEquals("actor 数 = 下限时应返回下限",
                configured, ActorRuntimeMailboxRecycler.resolveScanBatch(configured, 1_000L, configured));
        assertEquals("actor 数 < 下限时应收敛到 actor 数",
                configured - 1, ActorRuntimeMailboxRecycler.resolveScanBatch(configured - 1, 1_000L, configured));
        assertEquals("actor 数为 1 时应返回 1",
                1, ActorRuntimeMailboxRecycler.resolveScanBatch(1, 1_000L, configured));
        assertEquals("actor 数非法（0）时按下限 1 兜底",
                1, ActorRuntimeMailboxRecycler.resolveScanBatch(0, 1_000L, 0));
    }

    /**
     * 批量必须封顶到 actor 数：超过 actor 数没有意义，且会让"本轮是否扫完"的判断失真。
     */
    @Test(timeout = 10_000L)
    public void shouldNeverExceedActorCount() {
        int batch = ActorRuntimeMailboxRecycler.resolveScanBatch(10, 600_000L, 1_024);
        assertEquals("批量必须封顶到 actor 数", 10, batch);
    }

    /**
     * 核心不变量：<b>全量一轮（ceil(N / 批量) × 周期）不允许超过目标时长</b>。
     * <p>
     * 这条不变量的意义：回归后（批量固定 1024）2 万 actor × 30s 周期的一轮要 10 分钟，
     * 于是"空闲 5 分钟回收"实际变成 15 分钟；有了自适应，回收延迟重新有上界。
     */
    @Test(timeout = 10_000L)
    public void shouldBoundFullScanPassByTargetDuration() {
        int[] actorCounts = {1, 100, 5_000, 20_000, 100_000};
        long[] intervals = {1_000L, 30_000L, 300_000L};

        for (int actorCount : actorCounts) {
            for (long interval : intervals) {
                int batch = ActorRuntimeMailboxRecycler.resolveScanBatch(
                        actorCount, interval, ActorRuntimeDefaults.RECYCLE_SCAN_BATCH_SIZE);
                long rounds = (actorCount + (long) batch - 1) / batch;
                long passMs = rounds * interval;
                assertTrue(
                        "全量一轮必须 <= 目标时长：actorCount=" + actorCount + ", intervalMs=" + interval
                                + ", batch=" + batch + ", passMs=" + passMs + ", targetMs=" + TARGET_FULL_PASS_MS,
                        passMs <= TARGET_FULL_PASS_MS);
            }
        }
    }

    /**
     * 批量必须真的"放大"：旧口径下 2 万 actor / 300s 周期仍用 1024 会跑 3 轮以上，
     * 自适应后应把批量抬到 2 万（一轮跑完）。
     */
    @Test(timeout = 10_000L)
    public void shouldEnlargeBatchForLargeActorCount() {
        int batch = ActorRuntimeMailboxRecycler.resolveScanBatch(20_000, TARGET_FULL_PASS_MS, ActorRuntimeDefaults.RECYCLE_SCAN_BATCH_SIZE);
        assertTrue("2 万 actor / 300s 周期时批量必须放大到能一轮跑完，实际=" + batch,
                batch >= 20_000);
    }

    /**
     * 快照接线：{@link ActorRuntimeMonitor#snapshot(ActorLane)} 必须反映模块做过的提交，
     * 且邮箱数是"当前存活 actor 数"而不是历史累计值。
     */
    @Test(timeout = 60_000L)
    public void shouldExposeMailboxCountThroughMonitor() throws Exception {
        ObservableEntry entry = new ObservableEntry();
        for (long actorId = 1L; actorId <= 3L; actorId++) {
            assertEquals(1, entry.invoke(actorId).get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS).intValue());
        }

        ActorRuntime swornRuntime = ActorRuntimeTestSupport.runtimesOf(ActorManager.INSTANCE)
                .get(ActorLane.CRITICAL);
        assertNotNull("sworn 档位 runtime 应按需创建", swornRuntime);
        for (long actorId = 1L; actorId <= 3L; actorId++) {
            assertNotNull("邮箱必须存在于 sworn runtime 上，actorId=" + actorId,
                    ActorRuntimeTestSupport.mailboxMapOf(swornRuntime)
                            .get("actortest-observability:team:" + actorId));
        }

        ActorRuntimeStats after = ActorRuntimeMonitor.snapshot(ActorLane.CRITICAL);
        assertNotNull("提交后必须能读到 sworn 档位快照", after);
        assertEquals("CRITICAL lane 快照的 lane 标记必须正确", ActorLane.CRITICAL, after.lane());
        assertTrue("快照邮箱数必须覆盖刚创建的全部邮箱，实际=" + after.mailboxCount(),
                after.mailboxCount() >= 3);
        assertTrue("快照邮箱数不得超过 runtime 的邮箱映射规模",
                after.mailboxCount() <= ActorRuntimeTestSupport.mailboxMapOf(swornRuntime).size());
        assertFalse("运行中的档位不得自报已关闭", after.shutdown());
        assertTrue("快照必须能打印为一行摘要： " + after.summary(), after.summary().contains("mailboxes="));
    }

    /**
     * 背压计数：邮箱满导致提交被拒时必须累加 {@code rejectedSubmissions}，
     * 否则线上无法回答"背压是否正在发生"。
     */
    @Test(timeout = 60_000L)
    public void shouldCountRejectedSubmissionsWhenMailboxIsFull() throws Exception {
        ActorRuntime runtime = ActorRuntimeTestSupport.newInMemoryRuntime(1, 1, 256, 1);
        try {
            CountDownLatch blocking = new CountDownLatch(1);
            CountDownLatch started = new CountDownLatch(1);
            runtime.submit("obs-reject:team:1", (ActorTask) () -> {
                started.countDown();
                awaitUninterruptibly(blocking);
            });
            assertTrue("第一条消息必须开始执行（占住唯一窗口）",
                    started.await(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS));

            // 窗口 = 1 → 第一条仍在执行；容量 = 1 → 第 2 条进队列，第 3 条必然背压。
            runtime.submit("obs-reject:team:1", (ActorTask) () -> {
            });
            long rejectedBefore = runtime.stats().rejectedSubmissions();
            try {
                runtime.submit("obs-reject:team:1", (ActorTask) () -> {
                });
                fail("邮箱满时必须拒绝提交");
            } catch (RejectedExecutionException expected) {
                // 预期路径
            }
            assertEquals("背压必须被计入快照", rejectedBefore + 1L, runtime.stats().rejectedSubmissions());
            assertTrue("快照必须自报运行中时间片数量", runtime.stats().runningSlices() >= 1);
            assertEquals("未关闭的 runtime 不得自报已关闭", false, runtime.stats().shutdown());

            blocking.countDown();
        } finally {
            ActorRuntimeTestSupport.shutdownQuietly(runtime);
        }
    }

    /**
     * 所有档位的快照集合不允许出现空元素（监控任务会直接遍历它做上报）。
     */
    @Test(timeout = 30_000L)
    public void shouldReturnNonNullElementsForAllProfiles() {
        List<ActorRuntimeStats> snapshot = ActorRuntimeMonitor.snapshot();
        assertNotNull(snapshot);
        for (ActorRuntimeStats stats : snapshot) {
            assertNotNull("快照元素不得为 null", stats);
            assertNotNull("快照必须带 lane", stats.lane());
        }
        if (ActorRuntimeMonitor.snapshot(ActorLane.NORMAL) != null) {
            assertEquals("同一 lane 在集合里只能出现一次",
                    snapshot.stream().filter(s -> s.lane() == ActorLane.NORMAL).count(), 1L);
        }
    }

    /**
     * 慢时间片告警：消息体执行超过 {@link ActorRuntimeDefaults#SLOW_SLICE_WARN_MS} 时，
     * 看门狗必须真的走到观测面的告警路径。
     * <p>
     * <b>为什么用"邮箱上的限流标记"当证据，而不是抓日志</b>：日志走异步 appender，
     * 在用例里抓取不稳（会变成飘用例）；而标记
     * （{@code ActorMailbox#tryMarkSlowSliceWarned}）只在告警<b>成功发出</b>后被抢占写入，
     * 所以"标记 &gt; 0"等价于"告警发生过"，且是确定性的。
     * <p>
     * 观测面拆成协作者后，这条路径变成"看门狗 → 观测面 → 邮箱"：转发一旦漏掉，
     * 现象是线上"消息卡住没有任何日志"，属于最难查的一类（没有报错、只是没有告警）。
     */
    @Test(timeout = 60_000L)
    public void shouldWarnWhenSliceRunsLongerThanThreshold() {
        ActorRuntime runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 8, 256, 64);
        try {
            String actorId = "obs-slow-slice:team:1";
            // 消息体要比阈值多睡出一个"看门狗周期 + 余量"：告警只能在
            // [阈值, 消息体结束) 这段窗口里被观察到，窗口若只剩 2s，
            // 一次被推迟的 tick（整套用例共享只有 2 线程的控制面调度器）就会让标记永远写不上。
            runtime.submit(actorId, (ActorTask) () -> ActorRuntimeTestSupport.sleepMillisUninterruptibly(
                    ActorRuntimeDefaults.SLOW_SLICE_WARN_MS + 3L * ActorRuntimeDefaults.DISPATCHER_WATCHDOG_MS));
            assertTrue("邮箱应已创建", ActorRuntimeTestSupport.waitUntil(
                    () -> ActorRuntimeTestSupport.mailboxMapOf(runtime).containsKey(actorId), 5L));
            Object mailbox = ActorRuntimeTestSupport.mailboxMapOf(runtime).get(actorId);

            // 看门狗周期 1s + 阈值 5s → 最坏约 6s 内必须告警；上限给 20s。
            assertTrue("执行超时的时间片必须被告警（限流标记 = 告警确实发出过）",
                    ActorRuntimeTestSupport.waitUntil(
                            () -> ActorRuntimeTestSupport.slowSliceWarnedAtMillisOf(mailbox) > 0L, 20L));
        } finally {
            ActorRuntimeTestSupport.shutdownQuietly(runtime);
        }
    }

    @Test(timeout = 60_000L)
    public void sliceFinishedAfterThresholdWarnsWithoutWaitingForTick() throws Exception {
        ActorRuntime runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 8, 256, 64);
        try {
            String actorId = "obs-slow-finish:team:1";
            // 不睡：直接在时间片里把开始时间推回到阈值之前，模拟"这一片已经跑了很久"。
            runtime.submit(actorId, (ActorTask) () -> {
                Object mailbox = ActorRuntimeTestSupport.mailboxMapOf(runtime).get(actorId);
                ActorRuntimeTestSupport.backdateSliceStart(mailbox,
                        ActorRuntimeDefaults.SLOW_SLICE_WARN_MS + 1L);
            });
            assertTrue("邮箱应已创建", ActorRuntimeTestSupport.waitUntil(
                    () -> ActorRuntimeTestSupport.mailboxMapOf(runtime).containsKey(actorId), 5L));
            Object mailbox = ActorRuntimeTestSupport.mailboxMapOf(runtime).get(actorId);

            // 结束补判是确定性的：不依赖看门狗 tick 恰好落在 [阈值, 结束) 窗口内。
            assertTrue("时间片结束时已超阈值就必须告警（不依赖 tick 落点）",
                    ActorRuntimeTestSupport.waitUntil(
                            () -> ActorRuntimeTestSupport.slowSliceWarnedAtMillisOf(mailbox) > 0L, 5L));
        } finally {
            ActorRuntimeTestSupport.shutdownQuietly(runtime);
        }
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 声明 SWORN 档位的测试入口（可观测性用例需要确定落到哪个档位的 runtime）。
     */
    private static final class ObservableEntry extends ActorTypeEntry {
        private ObservableEntry() {
            super("actortest-observability", ActorLane.CRITICAL, 4);
        }

        private java.util.concurrent.CompletableFuture<Integer> invoke(long actorId) {
            return invoke(ActorKey.of("actortest-observability", "team", actorId), () -> 1);
        }
    }
}
