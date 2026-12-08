package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorLifecyclePolicy;
import com.zyd.game.actor.pool.ActorMailboxConfig;
import com.zyd.game.actor.pool.ActorMailboxConfigResolver;
import com.zyd.game.actor.pool.ActorTask;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertTrue;

/**
 * Phase 3：模块额度打满时的调度公平性与等待队列正确性。
 * <p>
 * 覆盖两条曾经会出问题的路径：
 * <ul>
 *   <li><b>自续跑只看窗口、不看模块额度</b>：窗口很富余但模块额度只有 1 时，热点 actor
 *       会在一次 runMailbox 里无限自续跑，把同模块的其它邮箱饿死。</li>
 *   <li><b>靠 {@code parkNanos(1ms)} + 回 ready 队列轮转</b>：既会连坐同 runtime 的其它模块，
 *       又需要正确的唤醒协议；等待队列一旦丢唤醒，等待者会永久沉睡。</li>
 * </ul>
 */
public class ActorModulePermitWaitQueueTest {

    /**
     * 给所有邮箱绑定同一个模块许可（模拟"同一 module 的多个 actor 共享额度"）。
     */
    private static ActorMailboxConfigResolver resolverWithGate(ModulePermitGate gate) {
        return actorId -> new ActorMailboxConfig(
                ActorLifecyclePolicy.ALWAYS_ALIVE,
                1024,
                gate,
                null
        );
    }

    /**
     * 模块额度=1、窗口富余：热点 actor 不能靠"自续跑"独吞额度，必须让同模块的兄弟 actor 有机会执行。
     * <p>
     * 旧实现 {@code canSelfContinueNow()} 只看全局窗口：窗口有余量就继续跑，于是 a1 会把 50 条消息
     * 一口气跑完，a2 只能等它全部结束。修复后自续跑还要求"模块有富余且无等待者"，
     * 所以 a1 跑完首个时间片（时间片=1）就让出，a2 能在 a1 跑完之前执行。
     */
    @Test(timeout = 60_000L)
    public void saturatedModuleDoesNotStarveSiblingActorThroughSelfContinue() throws Exception {
        ModulePermitGate gate = new ModulePermitGate(1);
        ActorRuntime runtime = ActorRuntimeTestSupport.newInMemoryRuntime(16, 1, 256, 512);
        runtime.setMailboxConfigResolver(resolverWithGate(gate));
        try {
            int total = 50;
            AtomicInteger a1Done = new AtomicInteger();
            CountDownLatch a1Started = new CountDownLatch(1);
            CountDownLatch releaseA1First = new CountDownLatch(1);
            CountDownLatch a2Ran = new CountDownLatch(1);
            String a1 = "p3fair:mod:a1";
            String a2 = "p3fair:mod:a2";

            // 先让 a1 的第 1 条卡在执行中，确保"a1 还有大量积压 + a2 已入队"这个前提成立，
            // 不依赖主线程与调度线程的竞速（否则全量并发跑时 A2 可能晚于 A1 跑完才提交）。
            runtime.submit(a1, (ActorTask) () -> {
                a1Started.countDown();
                awaitQuietly(releaseA1First);
                a1Done.incrementAndGet();
            });
            assertTrue("a1 首条应开始执行", a1Started.await(10, TimeUnit.SECONDS));

            for (int i = 0; i < total - 1; i++) {
                runtime.submit(a1, (ActorTask) a1Done::incrementAndGet);
            }
            runtime.submit(a2, (ActorTask) a2Ran::countDown);

            // 等 A2 真正被登记到模块等待队列再放行 A1 —— 否则"A1 释放许可时 A2 还没入队"
            // 会让断言依赖调度时序（全量并发跑时偶发把 A1 的 49 条跑完）。
            assertTrue("A2 应被登记到模块等待队列（说明模块额度确实被打满）",
                    ActorRuntimeTestSupport.waitUntil(gate::hasWaiters, 10L));

            releaseA1First.countDown();

            assertTrue("兄弟 actor 必须得到执行（丢唤醒/饿死会在这里超时）", a2Ran.await(10, TimeUnit.SECONDS));
            int finishedWhenA2Ran = a1Done.get();
            assertTrue("模块额度打满时热点 actor 不得靠自续跑独吞（A2 执行时 A1 已完成 "
                            + finishedWhenA2Ran + "/" + total + " 条）",
                    finishedWhenA2Ran < total);
        } finally {
            ActorRuntimeTestSupport.shutdownQuietly(runtime);
        }
    }

    /** 等闩；被中断时恢复标志（吞掉中断会让"卡住"变成"静默跳过"）。 */
    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 大量等待者 + 模块额度=2：所有消息都必须最终完成。
     * <p>
     * 这是等待队列"无丢唤醒"的压测：如果 {@code tryAcquireOrPark} 的锁内二次检查写错，
     * 会有邮箱在 release 之后才入队、此后再没有人唤醒它 —— 表现为用例超时而不是断言失败。
     */
    @Test(timeout = 60_000L)
    public void manyWaitersAllProgressWithoutLostWakeup() throws Exception {
        ModulePermitGate gate = new ModulePermitGate(2);
        ActorRuntime runtime = ActorRuntimeTestSupport.newInMemoryRuntime(32, 4, 1024, 1024);
        runtime.setMailboxConfigResolver(resolverWithGate(gate));
        try {
            int actors = 64;
            int perActor = 50;
            CountDownLatch done = new CountDownLatch(actors * perActor);
            for (int a = 0; a < actors; a++) {
                String actorId = "p3wake:mod:" + a;
                for (int i = 0; i < perActor; i++) {
                    runtime.submit(actorId, (ActorTask) done::countDown);
                }
            }
            assertTrue("所有消息都必须在有限时间内完成（丢唤醒会永久卡住）", done.await(30, TimeUnit.SECONDS));
        } finally {
            ActorRuntimeTestSupport.shutdownQuietly(runtime);
        }
    }
}
