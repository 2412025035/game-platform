package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorMailboxConfig;
import com.zyd.game.actor.pool.ActorTask;

import org.junit.After;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertTrue;

/**
 * F1 回归：<b>等模块许可的邮箱不得占着并发窗口许可</b>（否则热点模块会把窗口吃满，饿死其它模块）。
 * <p>
 * 缺陷场景（修复前实测 848ms）：窗口=2、模块 M 与模块 N 的模块许可各 1。
 * <ol>
 *   <li>M 的第一条消息（1 秒）持有窗口许可 1 + 模块 M 许可；</li>
 *   <li>M 的第二条消息拿到窗口许可 2 后<b>阻塞在模块 M 许可上</b> → 窗口已满；</li>
 *   <li>N 的消息明明有自己的模块许可，却只能等 M 的慢消息结束。</li>
 * </ol>
 * 修复方式：dispatcher 先 {@code tryAcquire} 模块许可（拿不到就退让 1ms 后回队尾，不占窗口），
 * 再取窗口许可；模块许可随执行收尾归还。修复后实测 N 的延迟 ≈1ms。
 */
public class ActorModulePermitIsolationTest {
    private ActorRuntime runtime;

    @After
    public void tearDown() {
        ActorRuntimeTestSupport.shutdownQuietly(runtime);
        runtime = null;
    }

    /**
     * 等待模块许可的邮箱不占窗口 → 其它模块的消息应立刻执行（而不是等到慢消息结束）。
     */
    @Test(timeout = 60_000L)
    public void shouldNotStarveOtherModuleWhileWaitingForModulePermit() throws Exception {
        runtime = ActorRuntimeTestSupport.newInMemoryRuntime(2, 8, 256, 64);
        ModulePermitGate moduleMPermit = new ModulePermitGate(1);
        ModulePermitGate moduleNPermit = new ModulePermitGate(1);
        runtime.setMailboxConfigResolver(actorId -> new ActorMailboxConfig(
                null,
                64,
                actorId.startsWith("permit-m:") ? moduleMPermit : moduleNPermit,
                null
        ));

        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch otherModuleRan = new CountDownLatch(1);

        // 1) 模块 M 的慢消息：占住窗口许可 1 + 模块 M 的唯一模块许可
        runtime.submit("permit-m:task:1", (ActorTask) () -> {
            slowStarted.countDown();
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(1_000L);
        });
        assertTrue("慢消息应开始执行", slowStarted.await(5, TimeUnit.SECONDS));

        // 2) 模块 M 的第二条消息：只能抢到模块许可之外的窗口许可（修复前它会占住第二个窗口许可并干等）
        runtime.submit("permit-m:task:2", (ActorTask) () -> {
        });
        ActorRuntimeTestSupport.sleepMillisUninterruptibly(150L);

        // 3) 模块 N 的消息：必须立刻执行
        AtomicLong otherModuleSubmitAt = new AtomicLong(System.currentTimeMillis());
        runtime.submit("permit-n:task:1", (ActorTask) otherModuleRan::countDown);

        assertTrue("其它模块的消息应被执行", otherModuleRan.await(10, TimeUnit.SECONDS));
        long elapsed = System.currentTimeMillis() - otherModuleSubmitAt.get();
        assertTrue("等待模块许可不得占窗口许可：其它模块延迟 " + elapsed + "ms（修复前约 850ms）",
                elapsed < 300L);
    }

    /**
     * 模块许可额度仍然生效：同一模块并发执行的邮箱数不超过额度。
     * <p>
     * 用一个额度=1、每片较慢的模块，观察"同时执行中的邮箱数"峰值始终为 1。
     */
    @Test(timeout = 60_000L)
    public void shouldStillLimitConcurrentMailboxesPerModule() throws Exception {
        runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 4, 256, 64);
        ModulePermitGate singlePermit = new ModulePermitGate(1);
        runtime.setMailboxConfigResolver(actorId -> new ActorMailboxConfig(null, 64, singlePermit, null));

        AtomicLong concurrent = new AtomicLong();
        AtomicLong peak = new AtomicLong();
        int mailboxes = 4;
        CountDownLatch done = new CountDownLatch(mailboxes);
        for (int i = 0; i < mailboxes; i++) {
            runtime.submit("permit-limit:task:" + i, (ActorTask) () -> {
                long nowConcurrent = concurrent.incrementAndGet();
                peak.accumulateAndGet(nowConcurrent, Math::max);
                ActorRuntimeTestSupport.sleepMillisUninterruptibly(50L);
                concurrent.decrementAndGet();
                done.countDown();
            });
        }

        assertTrue("所有消息应执行完", done.await(20, TimeUnit.SECONDS));
        assertTrue("模块许可=1 时，同一模块同时执行的邮箱数峰值应为 1，实测 " + peak.get(), peak.get() == 1L);
    }
}
