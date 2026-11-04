package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorLifecyclePolicy;
import com.zyd.game.actor.pool.ActorRecycleStats;
import com.zyd.game.actor.pool.ActorTask;

import org.junit.After;
import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * 回收<b>空转保护</b>的回归：没有任何邮箱要求回收时，一次扫描都不该发生（2026-09-23）。
 * <p>
 * <b>缺陷（修复前）</b>：触发策略含数量/压力通道时回收线程<b>一定</b>会启动，而
 * "默认 {@code ALWAYS_ALIVE} + {@code HYBRID_ALL}"（= 生产配置
 * {@code lifecycle="ALWAYS_ALIVE"} / {@code recycleTrigger="HYBRID_ALL"}）下它
 * <b>永远扫不出任何东西</b>，代价却照付：
 * <ul>
 *   <li>每个扫描节拍拍一次 {@code mailboxMap.keySet()} 快照（10 万 actor ≈ 80 万字节引用数组）；</li>
 *   <li><b>每次提交</b>都要在 {@code onResourcePressure()} 里取当前时间、算两个百分比
 *       （两次除法 + 若干 volatile 读），只为了决定"要不要扫描一个永远扫不出东西的集合"。</li>
 * </ul>
 * <b>契约（修复后）</b>：回收器维护"要求回收的邮箱数"，它为 0 时上述两条路径都在一次
 * volatile 读之后返回 —— 观测量就是 {@code scannedMailboxes} 恒为 0。
 * <p>
 * 本用例的两条必须成对读：第一条断言"没有对象时不扫"，第二条断言"有对象时真的扫并摘除"。
 * 只有第一条时，"扫描根本没接线"也会绿（假通过）。
 */
public class ActorRecycleIdleGuardTest {
    /**
     * 扫描周期取运行时下限（1s）：用例要跨过多个节拍，不能等太久。
     */
    private static final long CHECK_MS = ActorRuntimeDefaults.MIN_MAILBOX_RECYCLER_CHECK_MS;

    /**
     * 提交的 actor 数：够多才看得出"每轮全量扫描"的差别，又不至于让用例变慢。
     */
    private static final int ACTOR_COUNT = 32;

    private ActorRuntime runtime;

    @After
    public void tearDown() {
        ActorRuntimeTestSupport.shutdownQuietly(runtime);
        runtime = null;
    }

    /**
     * 生产画像：默认永久保活 + 全量混合触发（含压力通道 → 回收线程构造期就启动）。
     * <p>
     * 压力阈值刻意配成 0%：若没有空转保护，<b>每次提交</b>都会命中压力触发并打信号，
     * 下个节拍就会扫描 —— 于是 {@code scannedMailboxes} 必然大于 0，用例失败。
     */
    @Test(timeout = 60_000L)
    public void shouldNotScanWhenNoMailboxWantsRecycling() throws Exception {
        runtime = newTriggerRuntime(ActorLifecyclePolicy.ALWAYS_ALIVE, true);

        for (int i = 0; i < ACTOR_COUNT; i++) {
            runtime.submit("idleguard:test:" + i, (ActorTask) () -> {
            });
        }
        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        assertTrue("预热后邮箱应全部就位",
                ActorRuntimeTestSupport.waitUntil(() -> mailboxes.size() == ACTOR_COUNT, 5L));

        // 跨过多个扫描节拍：这段时间里扫描线程一直在跑，只是没有工作可做。
        ActorRuntimeTestSupport.sleepMillisUninterruptibly(3 * CHECK_MS);

        ActorRecycleStats recycle = runtime.stats().recycle();
        assertEquals("没有任何邮箱要求回收时，可回收计数必须是 0", 0, recycle.recyclableMailboxes());
        assertEquals("没有任何邮箱要求回收时，一条都不该被扫描", 0L, recycle.scannedMailboxes());
        assertEquals("ALWAYS_ALIVE 的邮箱不得被回收", ACTOR_COUNT, mailboxes.size());
    }

    /**
     * 提交热路径上的压力探测也必须被短路（与上一条是<b>两条不同的保护</b>，必须分别守）。
     * <p>
     * 为什么不能靠 {@code scannedMailboxes} 判断这一条：扫描节拍自己的空转短路会把结果盖掉 ——
     * 即使提交路径每次都命中压力触发，扫描仍然不会发生，于是上一条用例照样绿。
     * 这里改为直接读"上一次压力触发的时间戳"：判定被短路时它<b>恒为 0</b>，
     * 没被短路时第一次提交就会写进当前时间。
     * <p>
     * 用纯压力触发策略（{@code shouldTriggerOnTick() = false}）构造，排除周期触发的干扰：
     * 这样"压力通道到底跑没跑"是唯一的变量。
     */
    @Test(timeout = 60_000L)
    public void shouldShortCircuitPressureProbeOnSubmitWhenNoMailboxWantsRecycling() throws Exception {
        runtime = newTriggerRuntime(ActorLifecyclePolicy.ALWAYS_ALIVE, false);

        for (int i = 0; i < ACTOR_COUNT; i++) {
            runtime.submit("idleguard:pressure:" + i, (ActorTask) () -> {
            });
        }
        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        assertTrue("预热后邮箱应全部就位",
                ActorRuntimeTestSupport.waitUntil(() -> mailboxes.size() == ACTOR_COUNT, 5L));

        assertEquals("没有任何邮箱要求回收时，提交路径不得执行压力判定（压力阈值配的是 0%，"
                        + "所以一旦判定就会立即命中）",
                0L, ActorRuntimeTestSupport.lastPressureTriggerAtMillisOf(runtime));
        assertEquals(0L, runtime.stats().recycle().scannedMailboxes());
    }

    /**
     * 新建邮箱时的数量触发判定也必须被短路（第三条保护，与前面两条是不同代码路径）。
     * <p>
     * 用"数量通道"构造（阈值 1、增长门槛 1 → 任何一次创建都满足条件）：
     * 判定一旦执行就会 CAS 出一个新的状态快照，所以断言"快照引用没变"即可。
     * 只看 {@code scannedMailboxes} 同样分不出来（扫描节拍自己的短路会盖掉结果）。
     */
    @Test(timeout = 60_000L)
    public void shouldShortCircuitCountTriggerOnActorCreatedWhenNoMailboxWantsRecycling() throws Exception {
        runtime = ActorRuntime.create(new ActorRuntimeSettings(
                4,
                64,
                256,
                64,
                ActorLifecyclePolicy.ALWAYS_ALIVE,
                CHECK_MS,
                ActorRecycleTriggerPolicy.countThresholdCooldown(1, 1, CHECK_MS)
        ));

        Object snapshotBefore = ActorRuntimeTestSupport.countTriggerSnapshotOf(runtime);
        for (int i = 0; i < ACTOR_COUNT; i++) {
            runtime.submit("idleguard:count:" + i, (ActorTask) () -> {
            });
        }
        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        assertTrue("预热后邮箱应全部就位",
                ActorRuntimeTestSupport.waitUntil(() -> mailboxes.size() == ACTOR_COUNT, 5L));

        assertSame("没有任何邮箱要求回收时，创建路径不得执行数量触发判定",
                snapshotBefore, ActorRuntimeTestSupport.countTriggerSnapshotOf(runtime));
        assertEquals(0L, runtime.stats().recycle().scannedMailboxes());
    }

    /**
     * 对照组：同一个触发策略，只把"该 actor 自己要求回收"这一条加上，
     * 扫描就必须真的发生、并且真的把它摘掉。
     * <p>
     * 没有这一条，上面两条用例在"扫描/压力判定根本没接线"时也会通过（0 == 0 永远成立）。
     * <p>
     * <b>只断言结论、不断言中间快照</b>：邮箱一进索引就算"要求回收"，扫描线程随时可能开始摘除，
     * 所以"此刻恰好 N 个邮箱 / 可回收计数恰好 N"是时间相关的断言（会飘），
     * 而"全部被摘除 + 摘除数到齐"与扫描进度无关。
     */
    @Test(timeout = 60_000L)
    public void shouldScanAndRecycleWhenMailboxAsksForRecycling() throws Exception {
        runtime = newTriggerRuntime(ActorLifecyclePolicy.ALWAYS_ALIVE, true);
        runtime.setMailboxConfigResolver(ActorRuntimeTestSupport.idleRecyclableResolver());

        for (int i = 0; i < ACTOR_COUNT; i++) {
            runtime.submit("idleguard:test:r" + i, (ActorTask) () -> {
            });
        }
        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);

        // 断言"结论"（全部被摘除 + 摘除数到齐），不断言中间快照：
        // 邮箱一进索引就算"要求回收"（1ms 空闲即满足），而扫描线程（1s 节拍）随时可以开始摘除，
        // 所以"此刻恰好 32 个邮箱 / 可回收计数恰好 32"是**时间相关**的 ——
        // 整包跑时它会飘（2026-09-24 实测挂过一次）。结论性断言与扫描进度无关，因此不会飘。
        // 条件里同时带上摘除数，是为了避开"map 已空、计数还没累加完"的瞬时窗口。
        assertTrue("空闲可回收的邮箱必须真的被摘除（这就是本用例要证明的结论）",
                ActorRuntimeTestSupport.waitUntil(
                        () -> mailboxes.isEmpty()
                                && runtime.stats().recycle().recycledMailboxes() >= ACTOR_COUNT,
                        15L));

        ActorRecycleStats after = runtime.stats().recycle();
        assertTrue("扫描必须真的发生（否则这条用例证明不了上面两条守的是什么）: " + after.summary(),
                after.scannedMailboxes() > 0L);
        assertEquals("摘除后必须回到 0，否则空转保护会失效", 0, after.recyclableMailboxes());
    }

    /**
     * 对照组（提交路径）：有邮箱要求回收时，提交路径上的压力判定必须真的执行。
     * <p>
     * 与"没有对象时恒为 0"成对，用来证明那一条不是因为"压力判定压根没接上"而通过的。
     */
    @Test(timeout = 60_000L)
    public void shouldRunPressureProbeOnSubmitWhenMailboxAsksForRecycling() throws Exception {
        runtime = newTriggerRuntime(ActorLifecyclePolicy.ALWAYS_ALIVE, false);
        runtime.setMailboxConfigResolver(ActorRuntimeTestSupport.idleRecyclableResolver());

        runtime.submit("idleguard:pressure:r1", (ActorTask) () -> {
        });

        assertTrue("有邮箱要求回收时，提交路径上的压力判定必须执行",
                ActorRuntimeTestSupport.waitUntil(
                        () -> ActorRuntimeTestSupport.lastPressureTriggerAtMillisOf(runtime) > 0L, 5L));
    }

    /**
     * 构造带"压力通道"的 runtime（压力阈值 0% 保证提交路径上的压力判定必然命中，
     * 于是"跑没跑"完全取决于空转保护，而不是取决于负载恰好够不够重）。
     *
     * @param withTickTrigger true 用全量混合（周期 + 数量 + 压力，= 生产画像）；
     *                        false 用纯压力触发（无周期节拍，隔离压力通道这一个变量）
     */
    private static ActorRuntime newTriggerRuntime(ActorLifecyclePolicy defaultPolicy, boolean withTickTrigger) {
        ActorRecycleTriggerPolicy triggerPolicy = withTickTrigger
                ? ActorRecycleTriggerPolicy.hybridAll(0, 1, CHECK_MS, 0, 0, CHECK_MS)
                : ActorRecycleTriggerPolicy.resourcePressureOnly(0, 0, CHECK_MS);
        return ActorRuntime.create(new ActorRuntimeSettings(
                4,
                64,
                256,
                64,
                defaultPolicy,
                CHECK_MS,
                triggerPolicy
        ));
    }
}
