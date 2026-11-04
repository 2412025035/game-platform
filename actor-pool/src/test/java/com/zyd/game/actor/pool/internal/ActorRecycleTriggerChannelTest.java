package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorIdleTimeoutPolicy;
import com.zyd.game.actor.pool.ActorLifecyclePolicy;
import com.zyd.game.actor.pool.ActorRecycleStats;
import com.zyd.game.actor.pool.ActorRecycleTriggerPreset;
import com.zyd.game.actor.pool.ActorTask;

import org.junit.After;
import org.junit.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 回收<b>触发通道</b>的回归（2026-09-24）。三条契约，各自都有过真实缺陷：
 * <ol>
 *   <li><b>事件触发必须立刻扫</b>：数量/压力命中后原先只置一个信号，而信号只在<b>下个扫描节拍</b>
 *       被消费 —— 于是"事件触发"的实际语义是"最多提前 0 秒"，响应延迟完全由扫描周期决定
 *       （生产 {@code mailboxRecyclerCheckMs="-1"} → 30s）。全量混合模式（生产 {@code recycleTrigger="HYBRID_ALL"}）下更彻底：
 *       {@code shouldTriggerOnTick()} 恒为 true，信号对"要不要扫"没有任何影响，两条通道纯装饰；</li>
 *   <li><b>能力判定必须在昂贵读数之前</b>：压力通道要算两个百分比，其中
 *       {@code readyQueueUsagePercent()} 会取 {@code LinkedBlockingDeque} 的锁
 *       （{@code size()} + {@code remainingCapacity()} 各一次）—— 而这一步原先无条件执行，
 *       即使压力通道根本没启用。判据：用假 {@link ActorRuntimeMailboxRecyclerPort} 与计数用的 Map
 *       直接数"读了几次"；</li>
 *   <li><b>三条通道各自要能自证动过没有</b>：只有 recyclable/scanned/recycled 时，
 *       "配了数量/压力通道却一直是 0 次"无法回答（见 {@link ActorRecycleStats} 的判据表）；</li>
 *   <li><b>"哪条通道开不开"只有一个真源</b>（2026-09-24）：原先同一个枚举被三个 switch 各判一遍，
 *       加预设漏改一处是静默的；现在写在 {@link ActorRecycleTriggerPreset} 里，
 *       并且 {@code countThreshold = 0} 与 {@code ActorRecycleTriggerState} 的"关闭"口径必须一致。</li>
 * </ol>
 * 第 2、3 组用例都用"关掉通道"与"打开通道"成对出现：只有前者时，"判定压根没接线"也会绿。
 */
public class ActorRecycleTriggerChannelTest {
    /**
     * 远大于用例等待窗口的扫描周期：把"周期节拍"这条通道排除掉，剩下的行为只能来自事件触发。
     */
    private static final long NO_HELPFUL_TICK_MS = 30_000L;
    /**
     * 扫描周期取运行时下限（1s）。
     */
    private static final long CHECK_MS = ActorRuntimeDefaults.MIN_MAILBOX_RECYCLER_CHECK_MS;
    /**
     * 空闲 1ms 即"允许回收"：让"扫到了就一定会被摘掉"成立，避免用例在判定条件上摇摆。
     */
    private static final Duration IDLE_1MS = Duration.ofMillis(1);

    private ActorRuntime runtime;

    @After
    public void tearDown() {
        ActorRuntimeTestSupport.shutdownQuietly(runtime);
        runtime = null;
    }

    /**
     * <b>核心用例</b>：压力触发必须<b>立刻</b>扫，而不是等下个节拍。
     * <p>
     * 构造：纯压力触发（{@code shouldTriggerOnTick() = false}）+ 30s 扫描周期 ——
     * 也就是说<b>周期通道一次都不会触发</b>，能不能在 5s 内收掉只能取决于事件通道是否立即执行。
     * 老实现下信号要等 30s 的节拍，本用例必然失败。
     * <p>
     * 时序：第一次提交用掉一次压力触发资格（冷却 1s）→ 等过冷却 → 第二次提交命中压力通道。
     */
    @Test(timeout = 60_000L)
    public void shouldScanImmediatelyWhenPressureTriggeredInsteadOfWaitingForTick() throws Exception {
        runtime = ActorRuntime.create(new ActorRuntimeSettings(
                4,
                64,
                256,
                64,
                new ActorIdleTimeoutPolicy("idle-1ms", IDLE_1MS),
                NO_HELPFUL_TICK_MS,
                ActorRecycleTriggerPolicy.resourcePressureOnly(0, 0, 1_000L)
        ));
        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        String idleActorId = "trigchannel:immediate:1";
        String triggerActorId = "trigchannel:immediate:2";

        runtime.submit(idleActorId, (ActorTask) () -> {
        });
        assertTrue("预热后邮箱应就位",
                ActorRuntimeTestSupport.waitUntil(() -> mailboxes.containsKey(idleActorId), 5L));

        // 第一次提交已经用掉一次压力触发资格（冷却 1s）：等过冷却，让第二次提交能命中压力通道。
        ActorRuntimeTestSupport.sleepMillisUninterruptibly(1_100L);
        runtime.submit(triggerActorId, (ActorTask) () -> {
        });

        assertTrue("压力触发必须立刻扫描（5s 内），不得等 " + (NO_HELPFUL_TICK_MS / 1000L) + "s 的扫描节拍",
                ActorRuntimeTestSupport.waitUntil(() -> !mailboxes.containsKey(idleActorId), 5L));
    }

    /**
     * 压力通道<b>关闭</b>时，提交路径不得读那两个百分比（其中一个是派发队列的锁）。
     */
    @Test(timeout = 30_000L)
    public void shouldNotReadResourceUsageWhenPressureChannelDisabled() {
        CountingHost host = new CountingHost();
        ActorRuntimeMailboxRecycler recycler = newRecycler(
                ActorRecycleTriggerPolicy.fixedIntervalOnly(), host, new CountingMap());
        try {
            recycler.ensureRunning();
            recycler.onMailboxCreated(recyclableMailbox("trigchannel:mailbox:1"));

            recycler.onResourcePressure();

            assertEquals("压力通道关闭时不得读并发许可使用率", 0, host.permitReads.get());
            assertEquals("压力通道关闭时不得读 ready 队列占用率（读它会抢派发队列的锁）",
                    0, host.queueReads.get());
        } finally {
            recycler.cancel();
        }
    }

    /**
     * 对照组：压力通道<b>启用</b>时必须真的读那两个值 —— 否则上一条用例在"压力判定压根没接上"时也会绿。
     */
    @Test(timeout = 30_000L)
    public void shouldReadResourceUsageWhenPressureChannelEnabled() {
        CountingHost host = new CountingHost();
        ActorRuntimeMailboxRecycler recycler = newRecycler(
                ActorRecycleTriggerPolicy.hybridAll(0, 1, CHECK_MS, 0, 0, CHECK_MS),
                host,
                new CountingMap());
        try {
            recycler.ensureRunning();
            recycler.onMailboxCreated(recyclableMailbox("trigchannel:mailbox:2"));

            recycler.onResourcePressure();

            assertTrue("压力通道启用时必须读并发许可使用率", host.permitReads.get() > 0);
            assertTrue("压力通道启用时必须读 ready 队列占用率", host.queueReads.get() > 0);
        } finally {
            recycler.cancel();
        }
    }

    /**
     * 数量通道<b>关闭</b>时，新建邮箱路径不得读 actor 总数。
     */
    @Test(timeout = 30_000L)
    public void shouldNotReadActorCountWhenCountChannelDisabled() {
        CountingMap mailboxMap = new CountingMap();
        ActorRuntimeMailboxRecycler recycler = newRecycler(
                ActorRecycleTriggerPolicy.resourcePressureOnly(0, 0, CHECK_MS),
                new CountingHost(),
                mailboxMap);
        try {
            recycler.ensureRunning();
            recycler.onMailboxCreated(recyclableMailbox("trigchannel:mailbox:3"));

            recycler.onActorCreated();

            assertEquals("数量通道关闭时不得读 actor 总数", 0, mailboxMap.sizeReads.get());
        } finally {
            recycler.cancel();
        }
    }

    /**
     * 对照组：数量通道<b>启用</b>时必须真的读 actor 总数。
     * <p>
     * 阈值刻意取 {@code > 0}：{@code threshold = 0} 在 state 层就是"关闭该通道"
     * （见 {@code ActorRecycleTriggerState#tryMarkCountTriggered}），
     * 所以 {@code 0} 配不出来"启用"这个前提 —— 这正是下一条用例守住的边界。
     */
    @Test(timeout = 30_000L)
    public void shouldReadActorCountWhenCountChannelEnabled() {
        CountingMap mailboxMap = new CountingMap();
        ActorRuntimeMailboxRecycler recycler = newRecycler(
                ActorRecycleTriggerPolicy.hybridAll(128, 1, CHECK_MS, 100, 100, CHECK_MS),
                new CountingHost(),
                mailboxMap);
        try {
            recycler.ensureRunning();
            recycler.onMailboxCreated(recyclableMailbox("trigchannel:mailbox:4"));

            recycler.onActorCreated();

            assertTrue("数量通道启用时必须读 actor 总数", mailboxMap.sizeReads.get() > 0);
        } finally {
            recycler.cancel();
        }
    }

    /**
     * <b>"通道是否启用"只能有一套口径</b>（2026-09-24 收敛）：{@code countThreshold = 0}
     * 在 {@code ActorRecycleTriggerState} 里是"关闭该通道"，字段注释也这么写 ——
     * 那么 {@code supportsCountTrigger()} 就必须一起返回 false，否则
     * "回收线程启动判定"与"实际触发判定"会给出相反答案（生产默认
     * {@code recycleCountTriggerThreshold=0} 正好落在这个组合上）。
     * <p>
     * 判别力来自右侧那一半：同样的 {@code HYBRID_ALL}，阈值从 0 改成 1 就必须变成"启用"。
     * 只断言左侧（false）时，"supportsCountTrigger 永远返回 false"也能通过。
     */
    @Test(timeout = 30_000L)
    public void countChannelIsOffWhenThresholdIsZero() {
        ActorRecycleTriggerPolicy zeroThreshold =
                ActorRecycleTriggerPolicy.hybridAll(0, 1, CHECK_MS, 100, 100, CHECK_MS);
        assertFalse("阈值 0 = 关闭数量通道（与 ActorRecycleTriggerState 同口径）",
                zeroThreshold.supportsCountTrigger());

        ActorRecycleTriggerPolicy positiveThreshold =
                ActorRecycleTriggerPolicy.hybridAll(1, 1, CHECK_MS, 100, 100, CHECK_MS);
        assertTrue("阈值 > 0 时数量通道必须是启用的", positiveThreshold.supportsCountTrigger());

        // 端到端：阈值 0 时新建 actor 连 actor 总数都不该读（与上一条对照组成对）。
        CountingMap mailboxMap = new CountingMap();
        ActorRuntimeMailboxRecycler recycler = newRecycler(zeroThreshold, new CountingHost(), mailboxMap);
        try {
            recycler.ensureRunning();
            recycler.onMailboxCreated(recyclableMailbox("trigchannel:mailbox:5"));
            recycler.onActorCreated();
            assertEquals("阈值 0 时数量通道关闭，不得读 actor 总数", 0, mailboxMap.sizeReads.get());
        } finally {
            recycler.cancel();
        }
    }

    /**
     * <b>枚举是"哪条通道开不开"的唯一真源</b>（2026-09-24 收敛）。
     * <p>
     * 为什么需要它：改之前 {@code ActorRecycleTriggerPolicy} 对同一个枚举有
     * <b>三个</b> 独立 switch，加预设时漏改一处的表现是<b>静默</b>的
     * （新预设的某条通道永远不触发，日志里没有任何痕迹）。本用例把
     * "枚举声明的三个布尔"与"策略实际回答的三个问题"逐一对齐：
     * 只要有人再写一个与枚举不一致的 switch，这里立刻失败。
     */
    @Test
    public void presetChannelsAreTheSingleSourceOfTruth() {
        for (ActorRecycleTriggerPreset preset : ActorRecycleTriggerPreset.values()) {
            ActorRecycleTriggerPolicy policy = ActorRecycleTriggerPolicy.of(
                    preset, 1, 1, CHECK_MS, 50, 50, CHECK_MS);
            assertEquals(preset + ": shouldTriggerOnTick 必须与 usesTickChannel 一致",
                    preset.usesTickChannel(), policy.shouldTriggerOnTick());
            assertEquals(preset + ": supportsCountTrigger 必须与 usesCountChannel 一致（阈值 > 0）",
                    preset.usesCountChannel(), policy.supportsCountTrigger());
            assertEquals(preset + ": supportsResourcePressureTrigger 必须与 usesPressureChannel 一致",
                    preset.usesPressureChannel(), policy.supportsResourcePressureTrigger());
        }
    }

    /**
     * 压力触发要能被计数，且<b>不得冒充周期节拍</b>（立即扫描走的是另一条路径）。
     * <p>
     * 构造上让这条断言真正有判别力：用<b>全量混合</b>（周期通道是启用的，
     * {@code shouldTriggerOnTick() = true}）+ <b>30s 扫描周期</b> —— 第一个周期节拍在 30s 之后，
     * 所以用例窗口内出现任何 {@code triggeredByTick > 0} 都只可能来自"立即扫描被算成了节拍"。
     * <p>
     * 数量通道刻意配 {@code threshold=0}（等于不触发），于是"没启用的通道计数为 0"也一并守住。
     */
    @Test(timeout = 60_000L)
    public void shouldCountPressureTriggerAndNotMistakeItForTick() throws Exception {
        runtime = ActorRuntime.create(new ActorRuntimeSettings(
                4,
                64,
                256,
                64,
                new ActorIdleTimeoutPolicy("idle-1ms", IDLE_1MS),
                NO_HELPFUL_TICK_MS,
                ActorRecycleTriggerPolicy.hybridAll(0, 1, CHECK_MS, 0, 0, 1_000L)
        ));

        runtime.submit("trigchannel:count:1", (ActorTask) () -> {
        });

        assertTrue("压力通道必须被计数（否则'配了却没生效'无法回答）",
                ActorRuntimeTestSupport.waitUntil(
                        () -> runtime.stats().recycle().triggeredByPressure() > 0L, 5L));
        assertEquals("立即扫描不得冒充周期节拍（周期通道要等 " + (NO_HELPFUL_TICK_MS / 1000L) + "s 才第一次节拍）",
                0L, runtime.stats().recycle().triggeredByTick());
        assertEquals("数量通道没命中，计数必须为 0", 0L, runtime.stats().recycle().triggeredByCount());
    }

    /**
     * 周期通道要能被计数（与上一条成对：一个只走事件、一个只走节拍）。
     */
    @Test(timeout = 60_000L)
    public void shouldCountTickTrigger() throws Exception {
        runtime = ActorRuntime.create(new ActorRuntimeSettings(
                4,
                64,
                256,
                64,
                new ActorIdleTimeoutPolicy("idle-1ms", IDLE_1MS),
                CHECK_MS,
                ActorRecycleTriggerPolicy.fixedIntervalOnly()
        ));

        runtime.submit("trigchannel:count:2", (ActorTask) () -> {
        });

        assertTrue("周期节拍必须被计数",
                ActorRuntimeTestSupport.waitUntil(
                        () -> runtime.stats().recycle().triggeredByTick() > 0L, 5L));
        assertEquals("周期通道没启用压力/数量判定，计数必须为 0",
                0L, runtime.stats().recycle().triggeredByPressure());
    }

    /**
     * 直接构造回收器（不经过 runtime），用假 Host 与计数 Map 观察"读了几次"。
     */
    private static ActorRuntimeMailboxRecycler newRecycler(
            ActorRecycleTriggerPolicy triggerPolicy,
            CountingHost host,
            CountingMap mailboxMap
    ) {
        return new ActorRuntimeMailboxRecycler(
                mailboxMap,
                new ActorRuntimeSettings(
                        4,
                        64,
                        256,
                        64,
                        ActorLifecyclePolicy.ALWAYS_ALIVE,
                        NO_HELPFUL_TICK_MS,
                        triggerPolicy),
                host);
    }

    /**
     * 造一个"自己要求回收"的邮箱（只有 {@code wantsRecycling()} 会被本组用例用到，
     * 所以 owner / 许可 / 工厂都可以为 null）。
     */
    private static ActorMailbox recyclableMailbox(String actorId) {
        return new ActorMailbox(
                null,
                actorId,
                new ActorIdleTimeoutPolicy("idle-1ms", IDLE_1MS),
                8,
                null,
                null);
    }

    /**
     * 假 Host：数"资源占用被读了几次"。
     */
    private static final class CountingHost implements ActorRuntimeMailboxRecyclerPort {
        private final AtomicInteger permitReads = new AtomicInteger();
        private final AtomicInteger queueReads = new AtomicInteger();

        @Override
        public boolean isActive() {
            return true;
        }

        @Override
        public boolean tryRemoveMailbox(ActorMailbox mailbox, long nowMillis) {
            return false;
        }

        @Override
        public int permitUsagePercent() {
            permitReads.incrementAndGet();
            return 0;
        }

        @Override
        public int readyQueueUsagePercent() {
            queueReads.incrementAndGet();
            return 0;
        }
    }

    /**
     * 计数用的邮箱索引：数"actor 总数被读了几次"。
     */
    private static final class CountingMap extends ConcurrentHashMap<String, ActorMailbox> {
        private final AtomicInteger sizeReads = new AtomicInteger();

        @Override
        public int size() {
            sizeReads.incrementAndGet();
            return super.size();
        }
    }
}
