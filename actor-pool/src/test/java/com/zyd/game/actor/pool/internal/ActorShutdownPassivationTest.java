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
}
