package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorMessageLevel;
import com.zyd.game.actor.pool.ActorShutdownDisposition;
import com.zyd.game.actor.pool.ManagedActor;
import com.zyd.game.actor.pool.PassivationOutcome;

import org.junit.After;
import org.junit.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 关闭语义专项：<b>关服时必须有状态 actor 的最后一次 passivation 与 onDestroy 回调</b>。
 * <p>
 * 背景（缺陷）：{@code shutdownGracefully} 原来只做"停止接收 → 丢弃可丢弃 → 排空必须消费 → 强制收敛"，
 * 对有状态 actor 既不投递 passivation，也不回调 onDestroy。在默认策略 {@code ALWAYS_ALIVE}
 * （不含空闲/离线条件 → 回收器永不发起 passivation）下，<b>actor 的待落库状态在进程退出时直接丢失</b>。
 * <p>
 * 本用例锁定修复后的契约：关闭流程会给每个"仍持有状态的邮箱"投递一次 passivation
 * （在自己的串行上下文中执行），并在最终收敛时回调 onDestroy。
 */
public class ActorShutdownPassivationTest {
    /**
     * 关服时必须执行一次 passivation：状态由它落库/快照，否则等于丢数据。
     */
    @Test(timeout = 60_000L)
    public void shouldPassivateStatefulActorOnShutdown() throws Exception {
        AtomicInteger passivateCalls = new AtomicInteger();
        ActorRuntime runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 64, 256, 64);
        try {
            runtime.setMailboxConfigResolver(ActorRuntimeTestSupport.idleRecyclableResolver(
                    actorId -> new PassivatingActor(passivateCalls)));

            String actorId = "shutdownpassivation:test:1";
            runtime.submitAction(actorId, actor -> {
            }, ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(200L);

            runtime.shutdownGracefully(3_000L);

            assertEquals("关服时必须给有状态 actor 最后一次 passivation 机会", 1, passivateCalls.get());
        } finally {
            ActorRuntimeTestSupport.shutdownQuietly(runtime);
        }
    }

    /**
     * 关服开始时 actor 正忙（队列里还有消息）：passivation 必须等它跑完再投递，且只投一次。
     * <p>
     * 这条守的是补投循环的"廉价预判"优化：循环先用不拿锁的预判跳过"已保存 / 在途"的邮箱，
     * 但"忙"的邮箱必须<b>每轮</b>都被问到 —— 一旦被误判成"不必再问"，它的状态就永远不落库。
     */
    @Test(timeout = 60_000L)
    public void shouldPassivateAfterBusyWorkWhenShutdownStartsWhileActorIsBusy() throws Exception {
        AtomicInteger passivateCalls = new AtomicInteger();
        ActorRuntime runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 64, 256, 64);
        try {
            runtime.setMailboxConfigResolver(ActorRuntimeTestSupport.idleRecyclableResolver(
                    actorId -> new PassivatingActor(passivateCalls)));

            String actorId = "shutdownbusy:test:1";
            // 先让 actor 建出来，再塞一条慢消息：关服开始时它必然在忙（队列非空 / 正在执行）。
            runtime.submitAction(actorId, actor -> {
            }, ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(200L);
            runtime.submitAction(actorId, actor -> ActorRuntimeTestSupport.sleepMillisUninterruptibly(300L),
                    ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(50L);

            runtime.shutdownGracefully(5_000L);

            assertEquals("忙完之后仍必须投递 passivation，且只能投一次", 1, passivateCalls.get());
        } finally {
            ActorRuntimeTestSupport.shutdownQuietly(runtime);
        }
    }

    /**
     * 最终收敛时必须回调 onDestroy（文档写明它是"通知"，但"不回调"会让持有句柄/注销监听的业务泄漏资源）。
     */
    @Test(timeout = 60_000L)
    public void shouldNotifyDestroyForResidualActorsOnShutdown() throws Exception {
        AtomicInteger destroyCalls = new AtomicInteger();
        ActorRuntime runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 64, 256, 64);
        try {
            runtime.setMailboxConfigResolver(ActorRuntimeTestSupport.idleRecyclableResolver(
                    actorId -> new DestroyNotifyingActor(destroyCalls)));

            String actorId = "shutdowndestroy:test:1";
            runtime.submitAction(actorId, actor -> {
            }, ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(200L);

            runtime.shutdownGracefully(3_000L);
            // onDestroy 跑在独立执行器上，给一点时间
            for (int i = 0; i < 50 && destroyCalls.get() == 0; i++) {
                ActorRuntimeTestSupport.sleepMillisUninterruptibly(20L);
            }

            assertEquals("关服收敛时必须回调一次 onDestroy", 1, destroyCalls.get());
        } finally {
            ActorRuntimeTestSupport.shutdownQuietly(runtime);
        }
    }

    /**
     * Phase 1 · 任务 1.2：关服等待条件不能只看「必须消费的消息」。
     * <p>
     * 我在关服前把邮箱置于 passivation 的退避窗口内，使首轮 {@code requestShutdownPassivation} 被挡住
     * （不投递、也不产生 MUST_CONSUME 消息）。此时队列为空、没有在途消息 —— 修复前的
     * {@code while (hasMustConsumePendingWork())} 直接为 false 跳过等待，随后「最后补投 + 立即 forceShutdown」
     * 会把刚投进去的 passivation 一起 fail 掉，onPassivate 根本没执行。
     * <p>
     * 修复后等待条件额外包含 {@code hasPendingShutdownPassivation}（持 actor 且未落库），
     * 我在关服线程跑到等待循环后清掉退避闸门，它必须完成一次 passivation 才收敛。
     */
    @Test(timeout = 60_000L)
    public void shouldWaitForUnsavedStatefulActorEvenWhenFirstPassivationRequestIsBlocked() throws Exception {
        AtomicInteger passivateCalls = new AtomicInteger();
        ActorRuntime runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 64, 256, 64);
        try {
            runtime.setMailboxConfigResolver(ActorRuntimeTestSupport.alwaysAliveResolver(
                    actorId -> new PassivatingActor(passivateCalls)));

            String actorId = "shutdownunsaved:test:1";
            runtime.submitAction(actorId, actor -> {
            }, ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(200L);

            Object mailbox = ActorRuntimeTestSupport.mailboxMapOf(runtime).get(actorId);
            assertNotNull("邮箱应已创建", mailbox);
            // 首轮 requestShutdownPassivation 会被这个未来时间点挡住，从而不产生任何 MUST_CONSUME 消息。
            ActorRuntimeTestSupport.setPassivationBackoffAt(mailbox, System.currentTimeMillis() + 60_000L);

            Thread shutdown = new Thread(() -> runtime.shutdownGracefully(8_000L), "test-shutdown-unsaved");
            shutdown.start();

            // 先让关服线程跑完「首轮补投 + 收敛判断」：
            // 旧实现此时会因 hasMustConsumePendingWork()==false 直接跳过等待并 forceShutdown，线程随即结束；
            // 新实现会因为「还有未落库状态」继续等待，线程仍存活。
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(300L);
            assertTrue("关服必须在还有未落库状态时继续等待（旧实现此时已收敛返回）", shutdown.isAlive());

            // 打开退避闸门：补投循环下一轮就能把 passivation 投进去并执行。
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            while (shutdown.isAlive() && System.nanoTime() < deadline) {
                ActorRuntimeTestSupport.clearPassivationBackoff(mailbox);
                ActorRuntimeTestSupport.sleepMillisUninterruptibly(30L);
            }
            shutdown.join(TimeUnit.SECONDS.toMillis(20L));

            assertEquals("首轮补投被退避挡住时，关服也必须等到状态落库，不能提前收敛", 1, passivateCalls.get());
        } finally {
            ActorRuntimeTestSupport.shutdownQuietly(runtime);
        }
    }

    /**
     * Phase 1 · 任务 1.2（续）：首次 passivation 返回 RETRY_LATER 时，关服不能「试一次就放弃」。
     * <p>
     * 修复前：RETRY_LATER 之后队列为空、无在途消息 → {@code hasMustConsumePendingWork()} 变 false →
     * 循环提前退出 → 最后补投（若退避已打开）入队后立刻被 {@code forceShutdown()} fail 掉。
     * 修复后：只要 actor 还持着未落库状态，循环就继续，直到 DESTROY 成功或超时。
     */
    @Test(timeout = 60_000L)
    public void shouldKeepRetryingPassivationDuringShutdownEvenAfterRetryLater() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        ActorRuntime runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 64, 256, 64);
        try {
            runtime.setMailboxConfigResolver(ActorRuntimeTestSupport.alwaysAliveResolver(
                    actorId -> new RetryThenDestroyActor(attempts)));

            String actorId = "shutdownretry:test:1";
            runtime.submitAction(actorId, actor -> {
            }, ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(200L);

            Object mailbox = ActorRuntimeTestSupport.mailboxMapOf(runtime).get(actorId);
            assertNotNull("邮箱应已创建", mailbox);

            Thread shutdown = new Thread(() -> runtime.shutdownGracefully(8_000L), "test-shutdown-retry");
            shutdown.start();

            // 首次 RETRY_LATER 会打开退避闸门；我持续清掉它，模拟「落库依赖已恢复」，直到关服收敛。
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            while (shutdown.isAlive() && System.nanoTime() < deadline) {
                ActorRuntimeTestSupport.clearPassivationBackoff(mailbox);
                ActorRuntimeTestSupport.sleepMillisUninterruptibly(30L);
            }
            shutdown.join(TimeUnit.SECONDS.toMillis(20L));

            assertTrue("RETRY_LATER 之后关服必须重试到成功（至少 2 次尝试）", attempts.get() >= 2);
        } finally {
            ActorRuntimeTestSupport.shutdownQuietly(runtime);
        }
    }

    /**
     * 记录 passivation 次数的有状态 actor。
     */
    private static final class PassivatingActor extends ManagedActor {
        private final AtomicInteger passivateCalls;

        private PassivatingActor(AtomicInteger passivateCalls) {
            this.passivateCalls = passivateCalls;
        }

        @Override
        public PassivationOutcome onPassivate() {
            passivateCalls.incrementAndGet();
            return PassivationOutcome.DESTROY;
        }
    }

    /**
     * 记录 onDestroy 次数的有状态 actor。
     */
    private static final class DestroyNotifyingActor extends ManagedActor {
        private final AtomicInteger destroyCalls;

        private DestroyNotifyingActor(AtomicInteger destroyCalls) {
            this.destroyCalls = destroyCalls;
        }

        @Override
        public void onDestroy() {
            destroyCalls.incrementAndGet();
        }
    }

    /**
     * 首次 passivation 失败（RETRY_LATER）、之后成功（DESTROY）的有状态 actor。
     */
    private static final class RetryThenDestroyActor extends ManagedActor {
        private final AtomicInteger attempts;

        private RetryThenDestroyActor(AtomicInteger attempts) {
            this.attempts = attempts;
        }

        @Override
        public PassivationOutcome onPassivate() {
            return attempts.incrementAndGet() == 1 ? PassivationOutcome.RETRY_LATER : PassivationOutcome.DESTROY;
        }
    }
}
