package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorAction;
import com.zyd.game.actor.pool.ActorFactory;
import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorRuntimeProfile;
import com.zyd.game.actor.pool.ManagedActor;
import com.zyd.game.actor.pool.ModuleActorEntry;
import com.zyd.game.actor.pool.PassivationOutcome;
import com.zyd.game.actor.pool.StatefulModuleActorEntry;

import org.junit.After;
import org.junit.Test;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 模块卸载（{@code ModuleActorEntry#shutdownModule()}）的完整语义回归。
 * <p>
 * "一次做全"的含义：注销绑定（新提交立刻失败）+ 摘除存量邮箱（含一次 passivation）+ 回收模块许可，
 * 三件事缺一不可 —— 否则业务会以为模块已卸载，而存量邮箱仍在跑代码、也不再被回收。
 * <p>
 * 同时锁定两条<b>安全边界</b>：
 * <ul>
 *   <li>卸载不会成为丢数据的理由：passivation 失败（落库失败）的邮箱不被摘除；</li>
 *   <li>注销后同一 module 名可以重新绑定<b>另一个</b>入口类（这正是"模块重建"的用法）。</li>
 * </ul>
 */
public class ActorModuleUnregisterTest {
    private static final String UNREGISTER_MODULE = "actortest-unregister";
    private static final String FAILING_PASSIVATION_MODULE = "actortest-unregister-failpassivation";

    @After
    public void tearDown() {
        // 模块表 / runtime 是进程级共享的，用例之间不互相依赖，这里只做尽力清理（未注册时忽略）。
        try {
            new UnregisterEntry();
        } catch (RuntimeException ignored) {
            // 冲突注册是预期路径：说明上一个用例没有卸载成功，忽略即可（不影响后续断言）
        }
    }

    /**
     * 卸载后：邮箱被摘除、actor 收到 passivation 与 onDestroy、后续提交立刻失败。
     */
    @Test(timeout = 60_000L)
    public void shouldRemoveMailboxesAndStopRoutingAfterUnregister() throws Exception {
        AtomicInteger passivateCalls = new AtomicInteger();
        AtomicInteger destroyCalls = new AtomicInteger();
        UnregisterEntry entry = new UnregisterEntry();
        entry.setActorFactoryForTest(actorId -> new TrackedActor(passivateCalls, destroyCalls));

        String actorId = UNREGISTER_MODULE + ":team:42";
        ActorRuntime runtime = runtimeOf(entry.runtimeProfileForTest());
        entry.dispatchAction(actorId, actor -> {
        });
        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        assertNotNull("卸载前邮箱应存在", waitForMailbox(mailboxes, actorId));

        int removed = entry.shutdownModule();

        assertEquals("应摘除该模块的 1 个邮箱；邮箱状态=" + ActorRuntimeTestSupport.describeMailbox(mailboxes.get(actorId)),
                1, removed);
        assertNull("卸载后邮箱必须从索引消失", mailboxes.get(actorId));
        assertEquals("卸载必须给有状态 actor 一次 passivation", 1, passivateCalls.get());
        assertTrue("卸载必须回调 onDestroy", waitForCount(destroyCalls, 1));

        try {
            entry.dispatchAction(actorId, actor -> {
            });
            fail("模块已注销 → 新提交必须以 IllegalStateException 失败（不得静默投进孤儿邮箱）");
        } catch (IllegalStateException expected) {
            assertTrue("报错必须点名 module：" + expected.getMessage(),
                    String.valueOf(expected.getMessage()).contains(UNREGISTER_MODULE));
        }
    }

    /**
     * 卸载后同名 module 可以绑定另一个入口类（"模块重建"路径）。
     */
    @Test(timeout = 60_000L)
    public void shouldAllowRebindingSameModuleAfterUnregister() throws Exception {
        UnregisterEntry first = new UnregisterEntry();
        first.shutdownModule();

        // 之前这里会抛"already bound to another entry class"
        ReboundEntry second = new ReboundEntry();
        second.dispatchAction(ReboundEntry.MODULE + ":team:7", actor -> {
        });
    }

    /**
     * passivation 失败时<b>不得摘除</b>邮箱：卸载不能成为丢数据的理由。
     */
    @Test(timeout = 60_000L)
    public void shouldKeepMailboxWhenPassivationFails() throws Exception {
        FailingPassivationEntry entry = new FailingPassivationEntry();
        String actorId = FAILING_PASSIVATION_MODULE + ":team:9";
        ActorRuntime runtime = runtimeOf(entry.runtimeProfileForTest());
        entry.dispatchAction(actorId, actor -> {
        });
        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        assertNotNull("卸载前邮箱应存在", waitForMailbox(mailboxes, actorId));

        int removed = entry.shutdownModule();

        assertEquals("passivation 未成功 → 不得摘除该邮箱", 0, removed);
        assertNotNull("邮箱必须保留（状态仍在待落库）", mailboxes.get(actorId));
    }

    // ------------------------------------------------------------------
    // 测试入口类：每个 module 一个入口类（框架契约）
    // ------------------------------------------------------------------

    /**
     * 可注入 actor 工厂、可直接按 actorId 投递的测试入口。
     */
    private static final class UnregisterEntry extends StatefulModuleActorEntry<TrackedActor> {
        private ActorFactory<TrackedActor> factory = actorId -> new TrackedActor(new AtomicInteger(), new AtomicInteger());

        private UnregisterEntry() {
            super(UNREGISTER_MODULE, ActorRuntimeProfile.GLOBAL, TrackedActor.class, 2);
        }

        private void setActorFactoryForTest(ActorFactory<TrackedActor> factory) {
            this.factory = factory;
        }

        private void dispatchAction(String actorId, ActorAction<TrackedActor> action) {
            submitActorCritical(ActorKey.decode(actorId), action);
        }

        private ActorRuntimeProfile runtimeProfileForTest() {
            return ActorRuntimeProfile.GLOBAL;
        }

        @Override
        protected TrackedActor createActor(ActorKey actorKey) {
            requireActorType(actorKey, "team");
            return factory.create(actorKey.encode());
        }
    }

    /**
     * 与 {@link UnregisterEntry} 抢同名 module 的第二个入口类（注销后应能成功注册）。
     */
    private static final class ReboundEntry extends StatefulModuleActorEntry<TrackedActor> {
        private static final String MODULE = "actortest-unregister-rebound";

        private ReboundEntry() {
            super(MODULE, ActorRuntimeProfile.GLOBAL, TrackedActor.class, 2);
        }

        private void dispatchAction(String actorId, ActorAction<TrackedActor> action) {
            submitActorCritical(ActorKey.decode(actorId), action);
        }

        @Override
        protected TrackedActor createActor(ActorKey actorKey) {
            requireActorType(actorKey, "team");
            return new TrackedActor(new AtomicInteger(), new AtomicInteger());
        }
    }

    /**
     * passivation 永远失败（模拟落库故障）的入口。
     */
    private static final class FailingPassivationEntry extends StatefulModuleActorEntry<TrackedActor> {
        private FailingPassivationEntry() {
            super(FAILING_PASSIVATION_MODULE, ActorRuntimeProfile.GLOBAL, TrackedActor.class, 2);
        }

        private void dispatchAction(String actorId, ActorAction<TrackedActor> action) {
            submitActorCritical(ActorKey.decode(actorId), action);
        }

        private ActorRuntimeProfile runtimeProfileForTest() {
            return ActorRuntimeProfile.GLOBAL;
        }

        @Override
        protected TrackedActor createActor(ActorKey actorKey) {
            requireActorType(actorKey, "team");
            return new TrackedActor(new AtomicInteger(), new AtomicInteger()) {
                @Override
                public PassivationOutcome onPassivate() {
                    return PassivationOutcome.RETRY_LATER;
                }
            };
        }
    }

    /**
     * 记录生命周期回调的测试 actor。
     */
    private static class TrackedActor extends ManagedActor {
        private final AtomicInteger passivateCalls;
        private final AtomicInteger destroyCalls;

        private TrackedActor(AtomicInteger passivateCalls, AtomicInteger destroyCalls) {
            this.passivateCalls = passivateCalls;
            this.destroyCalls = destroyCalls;
        }

        @Override
        public PassivationOutcome onPassivate() {
            passivateCalls.incrementAndGet();
            return PassivationOutcome.DESTROY;
        }

        @Override
        public void onDestroy() {
            destroyCalls.incrementAndGet();
        }
    }

    private static Object waitForMailbox(Map<String, Object> mailboxes, String actorId) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
        while (System.nanoTime() < deadline) {
            Object mailbox = mailboxes.get(actorId);
            if (mailbox != null) {
                return mailbox;
            }
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(20L);
        }
        return null;
    }

    private static boolean waitForCount(AtomicInteger counter, int expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
        while (System.nanoTime() < deadline) {
            if (counter.get() >= expected) {
                return true;
            }
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(20L);
        }
        return counter.get() >= expected;
    }

    private static ActorRuntime runtimeOf(ActorRuntimeProfile profile) {
        Map<ActorRuntimeProfile, ActorRuntime> runtimes = ActorRuntimeTestSupport.runtimesOf(ActorManager.INSTANCE);
        ActorRuntime runtime = runtimes.get(profile);
        assertNotNull("入口构造时应已创建该档位 runtime", runtime);
        return runtime;
    }
}
