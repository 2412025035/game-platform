package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorRuntimeProfile;
import com.zyd.game.actor.pool.ManagedActor;
import com.zyd.game.actor.pool.PassivationOutcome;
import com.zyd.game.actor.pool.StatefulModuleActorEntry;

import org.junit.After;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * D2 回归：模块<b>重绑</b>时必须阻止"跨周期复用旧 actor 实例"。
 * <p>
 * 缺陷背景：卸载时 passivation 失败 → 邮箱按设计保留（不丢状态）→ 但 actorId 仍是
 * {@code module:type:id}，于是重新绑定后新周期的提交会命中<b>上一个周期的邮箱</b>，
 * 直接拿到旧 actor 实例与旧状态（比重启进程更难排查的"串味"）。
 * <p>
 * 契约（修复后）：遗留邮箱会挡住重新绑定（fail-fast，报错含数量与样例 actorId），
 * 业务要么先修好坏掉的落库、要么显式 {@code discardModuleMailboxes} 丢弃。
 */
public class ActorModuleRebindGuardTest {
    private static final String MODULE = "actortest-rebind-guard";

    @After
    public void tearDown() {
        // 本用例的 module 名是共享的（框架契约：一个 module 一个入口类），因此逐个尝试解绑，
        // 再清掉可能残留的邮箱，保证用例之间互不影响（否则"上一次绑定了谁"会改变下一次的行为）。
        for (Class<?> entryType : new Class<?>[] {FailingEntry.class, SucceedingEntry.class, ReboundEntry.class}) {
            try {
                ActorManager.INSTANCE.unregisterModule(MODULE, entryType);
            } catch (RuntimeException ignored) {
                // 未绑定该入口类 → 忽略
            }
        }
        // 丢弃是"可能部分成功"的（邮箱正被占用时不打断执行），所以重试到清空为止：
        // 留下一个遗留邮箱，下一个用例的重绑就会在 requireNoOrphanMailboxes 处失败 ——
        // 表现是"用例互相影响"式的飘，而不是被测代码有问题。
        for (int attempt = 0; attempt < 20 && orphanMailboxCount() > 0; attempt++) {
            ActorManager.INSTANCE.discardModuleMailboxes(MODULE);
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(50L);
        }
        assertEquals("用例结束时不得留下本 module 的邮箱（否则污染下一个用例的重绑）",
                0, orphanMailboxCount());
    }

    /**
     * 本 module 在 GLOBAL 档位上残留的邮箱数（用例清理的判据）。
     */
    private static int orphanMailboxCount() {
        return runtimeOfGlobal().countMailboxesOfModule(MODULE);
    }

    /**
     * 危险 API 的前置校验：<b>仍在绑定中的 module 不允许丢弃邮箱</b>。
     * <p>
     * 否则一次误调用会把活跃 actor 的状态（刚入队的增量）直接丢掉 —— 这是"危险动作必须带护栏"
     * 的最小实现：丢弃只对已注销模块的遗留邮箱有意义。
     */
    @Test(timeout = 60_000L)
    public void shouldRefuseDiscardingMailboxesOfBoundModule() throws Exception {
        String actorId = MODULE + ":team:4";
        AtomicInteger createdActors = new AtomicInteger();

        FailingEntry bound = new FailingEntry(createdActors);
        bound.dispatch(actorId);
        awaitActorAndMailboxReady(actorId, createdActors);

        try {
            ActorManager.INSTANCE.discardModuleMailboxes(MODULE);
            fail("module 仍在绑定中时丢弃邮箱必须被拒绝");
        } catch (IllegalStateException expected) {
            String message = String.valueOf(expected.getMessage());
            assertTrue("报错必须点名 module：" + message, message.contains(MODULE));
            assertTrue("报错必须说明原因与处理方式：" + message, message.contains("unregisterModule"));
        }
        // 邮箱必须仍在（拒绝生效，没有误删）
        assertNotNull("被拒绝的丢弃不得真的摘掉邮箱",
                ActorRuntimeTestSupport.mailboxMapOf(runtimeOfGlobal()).get(actorId));
    }

    /**
     * 遗留邮箱存在时：重绑必须失败，且报错能定位（数量 + 样例 actorId + 处理建议）。
     */
    @Test(timeout = 60_000L)
    public void shouldRejectRebindWhileOrphanMailboxesExist() throws Exception {
        String actorId = MODULE + ":team:1";
        AtomicInteger createdActors = new AtomicInteger();

        FailingEntry first = new FailingEntry(createdActors);
        first.dispatch(actorId);
        // 必须先等到"actor 已创建"：passivation 只在有 actor 时才会失败，
        // 没等到就去卸载，测的是"邮箱还没建起来"而不是被测的守卫行为。
        awaitActorAndMailboxReady(actorId, createdActors);

        assertEquals("passivation 失败 → 邮箱按设计保留（不得丢状态）", 0, first.shutdownModule());

        try {
            new ReboundEntry(createdActors);
            fail("有遗留邮箱时重新绑定必须失败（否则新周期会复用旧 actor 实例）");
        } catch (IllegalStateException expected) {
            String message = String.valueOf(expected.getMessage());
            assertTrue("报错必须点名 module：" + message, message.contains(MODULE));
            assertTrue("报错必须给出遗留数量：" + message, message.contains("orphanCount=1"));
            assertTrue("报错必须给出样例 actorId：" + message, message.contains(actorId));
            assertTrue("报错必须给出处理建议：" + message, message.contains("discardModuleMailboxes"));
        }
    }

    /**
     * 显式丢弃遗留邮箱后：可以重绑，且新周期创建<b>新实例</b>（不再复用旧状态）。
     */
    @Test(timeout = 60_000L)
    public void shouldAllowRebindAfterExplicitDiscard() throws Exception {
        String actorId = MODULE + ":team:2";
        AtomicInteger createdActors = new AtomicInteger();

        FailingEntry first = new FailingEntry(createdActors);
        first.dispatch(actorId);
        // 等到邮箱进索引：丢弃的返回值（1）与"丢弃后必须没有遗留"都依赖它已建立。
        awaitActorAndMailboxReady(actorId, createdActors);
        first.shutdownModule();

        // 丢弃是"可能部分成功"的：API 契约明说"仍要求邮箱当前不被占用（不打断正在执行的消息），
        // 未成功的稍后可再调一次"。所以这里按契约重试到摘除为止，而不是赌
        // "shutdownModule 返回的那一刻邮箱恰好空闲"。
        //
        // 为什么会有这个窗口（实测，2026-09-28）：shutdownModule 的等待循环每 20ms 补投一次
        // passivation，而 15s 截止与"最后一次补投"之间只差一次 parkNanos —— 恰好落在
        // passivationRetryAtMillis 边界上时，最后一次补投会真的入队，于是返回瞬间邮箱在跑 passivation。
        // 实测：第一次丢弃返回 0 时，5ms 后再调一次就返回 1（本机 5 次运行里 1 次命中）。
        // 线程池版比虚拟线程版更容易命中，只是因为 passivation 的执行延迟差了几毫秒，
        // 不是"邮箱卡住了"—— 用"5ms 内可摘除"这条来区分两者，就不会把时序差异当成缺陷。
        int discarded = 0;
        for (int attempt = 0; attempt < 20 && orphanMailboxCount() > 0; attempt++) {
            discarded += ActorManager.INSTANCE.discardModuleMailboxes(MODULE);
            if (orphanMailboxCount() > 0) {
                ActorRuntimeTestSupport.sleepMillisUninterruptibly(20L);
            }
        }
        assertEquals("显式丢弃必须摘掉遗留邮箱", 1, discarded);

        ReboundEntry second = new ReboundEntry(createdActors);
        second.dispatch(actorId);

        // 不用固定 sleep：这里等的是"新实例被创建"这个事件，而不是"300ms 内一定被创建"。
        // 整包并发跑时共享 GLOBAL runtime，固定等待偶发不够 → 本用例曾经 3 次里挂 1 次。
        assertTrue("重绑后必须在超时内创建新实例",
                ActorRuntimeTestSupport.waitUntil(() -> createdActors.get() >= 2, 20L));

        assertEquals("重绑后必须是新周期的新实例（createdActors 从 1 变 2）", 2, createdActors.get());
        assertTrue("新实例应已 start（onCreate 被调用）", second.created.get() == 1);
    }

    /**
     * 干净卸载（passivation 成功）后可以<b>直接</b>重绑，不需要先丢弃。
     */
    @Test(timeout = 60_000L)
    public void shouldAllowRebindAfterCleanUnregister() throws Exception {
        String actorId = MODULE + ":team:3";
        AtomicInteger createdActors = new AtomicInteger();

        SucceedingEntry first = new SucceedingEntry(createdActors);
        first.dispatch(actorId);
        // 等到邮箱进索引：卸载返回值（1 = 摘掉了一个）要求它确实存在。
        awaitActorAndMailboxReady(actorId, createdActors);
        assertEquals("passivation 成功 → 邮箱应被摘除", 1, first.shutdownModule());
        assertNull("该 module 不应有遗留邮箱",
                ActorRuntimeTestSupport.mailboxMapOf(runtimeOfGlobal()).get(actorId));

        ReboundEntry second = new ReboundEntry(createdActors);
        second.dispatch(actorId);

        // 同 shouldAllowRebindAfterExplicitDiscard：等事件，不等固定时长。
        assertTrue("干净卸载后必须在超时内创建新实例",
                ActorRuntimeTestSupport.waitUntil(() -> createdActors.get() >= 2, 20L));

        assertEquals("干净卸载后重绑应创建新实例", 2, createdActors.get());
    }

    private static ActorRuntime runtimeOfGlobal() {
        ActorRuntime runtime = ActorRuntimeTestSupport.runtimesOf(ActorManager.INSTANCE).get(ActorRuntimeProfile.GLOBAL);
        assertTrue("GLOBAL 档位 runtime 应存在", runtime != null);
        return runtime;
    }

    /**
     * 等"actor 已创建且邮箱已进索引"，<b>不用固定 sleep</b>。
     * <p>
     * <b>为什么必须等事件</b>：{@code dispatch} 是异步的，固定 200ms 断言的是
     * "这台机器在这个负载下够快"，而不是"代码行为正确"。整包并发跑时共享 GLOBAL runtime，
     * 等待偶发不够的表现是用例<b>飘</b>（本用例曾经 3 次里挂 1 次），
     * 而飘的用例会让"绿"失去意义 —— 它本身是验证手段，不是被测对象。
     * <p>
     * <b>为什么两个条件都要</b>：本类的断言分别依赖"actor 存在"（passivation 才会失败/成功）
     * 与"邮箱在索引里"（拒绝丢弃时它必须还在、显式丢弃必须摘掉它）。只等其中一个都会留下窗口。
     * 等不到就失败，且失败信息能区分"没建起来"与"行为错"。
     *
     * @param actorId       本用例的 actorId
     * @param createdActors 该用例的 actor 创建计数器（{@code createActor} 里自增）
     */
    private static void awaitActorAndMailboxReady(String actorId, AtomicInteger createdActors) {
        assertTrue("actor 与邮箱必须在超时内就位（actorId=" + actorId
                        + "）；等不到说明它压根没建起来，不是被测行为的问题",
                ActorRuntimeTestSupport.waitUntil(
                        () -> createdActors.get() >= 1
                                && ActorRuntimeTestSupport.mailboxMapOf(runtimeOfGlobal()).containsKey(actorId),
                        20L));
    }

    /**
     * passivation 永远失败（模拟落库故障），因此卸载时邮箱会留下。
     */
    private static final class FailingEntry extends StatefulModuleActorEntry<GuardActor> {
        private final AtomicInteger createdActors;

        private FailingEntry(AtomicInteger createdActors) {
            super(MODULE, ActorRuntimeProfile.GLOBAL, GuardActor.class, 2);
            this.createdActors = createdActors;
        }

        private void dispatch(String actorId) {
            submitActorCritical(ActorKey.decode(actorId), GuardActor::touch);
        }

        @Override
        protected GuardActor createActor(ActorKey actorKey) {
            createdActors.incrementAndGet();
            return new GuardActor() {
                @Override
                public PassivationOutcome onPassivate() {
                    return PassivationOutcome.RETRY_LATER;
                }
            };
        }
    }

    /**
     * passivation 正常成功。
     */
    private static final class SucceedingEntry extends StatefulModuleActorEntry<GuardActor> {
        private final AtomicInteger createdActors;

        private SucceedingEntry(AtomicInteger createdActors) {
            super(MODULE, ActorRuntimeProfile.GLOBAL, GuardActor.class, 2);
            this.createdActors = createdActors;
        }

        private void dispatch(String actorId) {
            submitActorCritical(ActorKey.decode(actorId), GuardActor::touch);
        }

        @Override
        protected GuardActor createActor(ActorKey actorKey) {
            createdActors.incrementAndGet();
            return new GuardActor();
        }
    }

    /**
     * 重绑用的另一个入口类。
     */
    private static final class ReboundEntry extends StatefulModuleActorEntry<GuardActor> {
        private final AtomicInteger createdActors;
        private final AtomicInteger created = new AtomicInteger();

        private ReboundEntry(AtomicInteger createdActors) {
            super(MODULE, ActorRuntimeProfile.GLOBAL, GuardActor.class, 2);
            this.createdActors = createdActors;
        }

        private void dispatch(String actorId) {
            submitActorCritical(ActorKey.decode(actorId), GuardActor::touch);
        }

        @Override
        protected GuardActor createActor(ActorKey actorKey) {
            createdActors.incrementAndGet();
            created.incrementAndGet();
            return new GuardActor();
        }
    }

    /**
     * 记录被碰过几次的测试 actor。
     */
    private static class GuardActor extends ManagedActor {
        private int touched;

        private void touch() {
            touched++;
        }
    }
}
