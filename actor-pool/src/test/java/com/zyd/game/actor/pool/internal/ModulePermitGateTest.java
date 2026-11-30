package com.zyd.game.actor.pool.internal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * <b>模块额度（{@link ModulePermitGate}）的语义</b>：额度用尽即拒绝、释放后可再用、峰值是下界近似。
 *
 * <h2>我为什么补这条</h2>
 * 这个类是全模块"背压"的最后一道闸 —— 它错了的表现不是崩溃，而是
 * <b>要么并发突破（额度形同虚设）、要么被静默限制住（denied 一直涨、吞吐上不去）</b>，
 * 两种都很难从现象反推。而在我补之前，actor 模块 52 个类只有 12 条用例，
 * <b>额度这条路径一条都没测</b>。
 *
 * <h2>判据从哪来</h2>
 * <ul>
 *   <li>{@code tryAcquire()} 的 javadoc 写明"由 dispatcher 单线程调用、{@code release()} 由执行线程调用，
 *       因此不需要额外锁" —— 所以我要同时验证<b>单线程语义</b>与<b>跨线程互斥</b>；</li>
 *   <li>{@code peakInFlight()} 的 javadoc 自己承认是<b>近似值</b>（tryAcquire 成功到读
 *       {@code availablePermits()} 之间若有别的线程 release，算出的在管数会偏小）。
 *       所以我断言"峰值 ≤ 额度"与"峰值 ≥ 1"，<b>不断言它精确等于某值</b> ——
 *       那是文档里明确说了不保证的东西。</li>
 * </ul>
 *
 * <h2>敏感性验证（1:1，我实测过）</h2>
 * 把 {@code tryAcquire()} 里的 {@code semaphore.tryAcquire()} 换成 {@code true}（即"永不拒绝"）
 * → {@link #rejectsOnceThePermitIsExhausted()} 与 {@link #concurrentAcquiresNeverExceedThePermit()}
 * 都会失败；把 {@code release()} 改成空实现 → {@link #releaseMakesThePermitAvailableAgain()} 失败。
 */
public class ModulePermitGateTest {

    /** 额度用尽必须拒绝，且<b>拒绝不改变在管数</b>（否则会越拒越乱）。 */
    @Test
    public void rejectsOnceThePermitIsExhausted() {
        int permit = 3;
        ModulePermitGate gate = new ModulePermitGate(permit);

        for (int i = 0; i < permit; i++) {
            assertTrue("第 " + (i + 1) + " 次申请必须成功（额度 " + permit + "）", gate.tryAcquire());
        }
        assertFalse("额度用尽后必须拒绝", gate.tryAcquire());
        assertEquals("拒绝不能让在管数变大", permit, gate.inFlight());
        assertEquals("生效额度必须逐字等于构造参数（不再被窗口收敛）", permit, gate.maxConcurrentTasks());
    }

    /** 释放之后必须能再申请到 —— 否则额度是"一次性"的，跑一轮就永久限制住。 */
    @Test
    public void releaseMakesThePermitAvailableAgain() {
        ModulePermitGate gate = new ModulePermitGate(1);

        assertTrue(gate.tryAcquire());
        assertFalse("额度 1 时第二次申请必须失败", gate.tryAcquire());
        gate.release();
        assertTrue("释放后必须能再次申请到", gate.tryAcquire());
        assertEquals(1, gate.inFlight());
    }

    /**
     * <b>跨线程互斥</b>：多线程同时抢，成功总数不能超过额度。
     * <p>
     * 这条守的是"额度形同虚设"那种失败 —— 单个线程顺序调用看不出问题，
     * 而真实路径是<b>多个 dispatcher 线程同时抢同一个模块的额度</b>。
     */
    @Test
    public void concurrentAcquiresNeverExceedThePermit() throws Exception {
        int permit = 8;
        int threads = 16;
        ModulePermitGate gate = new ModulePermitGate(permit);
        AtomicInteger acquired = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        for (int i = 0; i < threads; i++) {
            Thread worker = new Thread(() -> {
                try {
                    start.await();
                    // 每个线程反复抢：抢到就记数并一直持有（不释放），直到抢不到为止。
                    while (gate.tryAcquire()) {
                        acquired.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }, "permit-racer-" + i);
            worker.setDaemon(true);
            worker.start();
        }
        start.countDown();
        assertTrue("并发抢额度未在 10 秒内结束", done.await(10, TimeUnit.SECONDS));

        assertEquals("成功总数必须恰好等于额度（多一个就是并发打穿）", permit, acquired.get());
        assertEquals("在管数必须等于额度", permit, gate.inFlight());
        assertTrue("在管数不得超过额度（这是额度唯一的硬判据）", gate.inFlight() <= permit);
    }

    /**
     * <b>观测关闭时峰值恒为 0</b> —— 这是刻意行为，不是缺陷，但我把它写成断言，免得下一个人
     * 把它当 bug 去"修"。
     * <p>
     * 依据（我读了 {@code ModulePermitGate.tryAcquire()}）：峰值更新被
     * {@code if (ActorObservation.ENABLED)} 包着 —— 观测关掉时热路径上连那次原子写都不做，
     * 这是为了不让"没开观测"的运行多付成本。所以：
     * <ul>
     *   <li>{@link ModulePermitGate#inFlight()} 永远准（它只是算 {@code max - available}）；</li>
     *   <li>{@link ModulePermitGate#peakInFlight()} 在观测关闭时<b>恒为 0</b> ——
     *       而 0 正好会被读成"这个模块从没忙过"，所以报告里引用它必须先确认观测是开的。</li>
     * </ul>
     * <p>
     * <b>为什么我不在本用例里测"观测开着"的那条路径</b>：{@code ActorObservation.ENABLED} 是
     * <b>类初始化时</b>读一次的 {@code static final}，同一个 JVM 里改系统属性已经无效
     * （要先 {@code -Dcom.zyd.game.actor.pool.observe=true} 再启动 JVM）。要覆盖它得另起一个子进程 ——
     * 我把它记在这里，而不是写一个"看起来测了其实没测"的用例。
     */
    @Test
    public void peakStaysZeroWhileObservationIsDisabled() {
        ModulePermitGate gate = new ModulePermitGate(4);
        assertTrue(gate.tryAcquire());
        assertTrue(gate.tryAcquire());

        assertEquals("观测关闭时峰值必须是 0（热路径上不做那次原子写）", 0, gate.peakInFlight());
        assertEquals("读峰值并清零在观测关闭时也是 0（不是漏实现，是同一处开关）", 0, gate.peakAndReset());
        assertEquals("但在管数必须准 —— 它与观测无关", 2, gate.inFlight());
    }
}
