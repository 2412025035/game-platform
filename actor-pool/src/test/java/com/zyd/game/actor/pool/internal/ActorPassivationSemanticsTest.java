package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorMessage;
import com.zyd.game.actor.pool.ActorMessageLevel;
import com.zyd.game.actor.pool.ActorRuntimeProfile;
import com.zyd.game.actor.pool.ActorShutdownDisposition;
import com.zyd.game.actor.pool.ManagedActor;
import com.zyd.game.actor.pool.PassivationOutcome;
import com.zyd.game.actor.pool.StatefulModuleActorEntry;

import org.junit.After;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * D3 / D5 / D6 的语义回归。
 * <ul>
 *   <li><b>D3</b>：{@code onDestroy} 必须"恰好一次" —— 摘除路径不止一条（回收/关服/卸载），
 *       而 {@code ConcurrentHashMap} 的遍历是弱一致的（已被并发摘除的邮箱仍可能被遍历到），
 *       所以 {@code detachActor()} 必须是原子的，否则同一个实例的 onDestroy 会被调用两次。</li>
 *   <li><b>D5</b>：passivation 失败后<b>仍会重试</b>（受退避节流），
 *       而且"卸载时的那次失败"不会把"关服的那次机会"提前吃掉。</li>
 *   <li><b>D6</b>：最后一次 passivation 成功后若<b>又有新消息</b>到达，该邮箱必须重新变成"需要保存"，
 *       不能因为"曾保存过一次"就被永久写死。</li>
 * </ul>
 */
public class ActorPassivationSemanticsTest {
    private static final String MODULE = "actortest-passivation-semantics";

    @After
    public void tearDown() {
        try {
            ActorManager.INSTANCE.unregisterModule(MODULE, RetryingEntry.class);
        } catch (RuntimeException ignored) {
            // 未绑定该入口类 → 忽略
        }
        ActorManager.INSTANCE.discardModuleMailboxes(MODULE);
    }

    /**
     * D3：两个线程并发派发销毁回调 → onDestroy 恰好一次。
     */
    @Test(timeout = 120_000L)
    public void shouldInvokeDestroyExactlyOnceUnderConcurrentDispatch() throws Exception {
        int iterations = 200;
        AtomicInteger destroyCalls = new AtomicInteger();

        for (int i = 0; i < iterations; i++) {
            ActorRuntime runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 64, 256, 64);
            try {
                runtime.setMailboxConfigResolver(ActorRuntimeTestSupport.idleRecyclableResolver(
                        actorId -> new ManagedActor() {
                            @Override
                            public void onDestroy() {
                                destroyCalls.incrementAndGet();
                            }
                        }));
                String actorId = "passivationsemantics:test:d" + i;
                runtime.submitAction(actorId, actor -> {
                }, ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
                ActorRuntimeTestSupport.sleepMillisUninterruptibly(20L);

                Object mailbox = ActorRuntimeTestSupport.mailboxMapOf(runtime).get(actorId);
                assertNotNull("邮箱应已创建", mailbox);

                CountDownLatch start = new CountDownLatch(1);
                CountDownLatch done = new CountDownLatch(2);
                for (int t = 0; t < 2; t++) {
                    new Thread(() -> {
                        try {
                            start.await();
                            ActorRuntimeTestSupport.dispatchActorDestroy(runtime, mailbox);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            done.countDown();
                        }
                    }).start();
                }
                start.countDown();
                assertTrue("两个线程应完成", done.await(10, TimeUnit.SECONDS));
            } finally {
                ActorRuntimeTestSupport.shutdownQuietly(runtime);
            }
        }
        // onDestroy 是"投递到执行器、异步执行"的 —— 框架的契约是"恰好一次"，不是"在 dispatchActorDestroy
        // 返回之前完成"。所以这里等"计数到位"再断言，而不是在最后一次派发后立刻断言。
        // 这条竞态与执行载体无关（虚拟线程同样异步），只是被踩到的概率不同：本用例每轮都新建一个
        // runtime（共 200 个），线程池版要为每个 onDestroy 任务创建平台线程，于是"最后一个回调还没跑"
        // 从"几乎不可能"变成"偶发"（线程池版 200 次运行里 1 次；虚拟线程版实测 8 次运行 0 次）。
        assertTrue("onDestroy 必须最终被调用（等待超时说明有 actor 的回调压根没跑）",
                ActorRuntimeTestSupport.waitUntil(() -> destroyCalls.get() >= iterations, 20L));
        // 到达目标后再留一小段观察期：只等 >= 就断言的话，"恰好一次"实际只验证了"至少一次"，
        // 而"多调用一次"正是本用例要守的缺陷 —— 它只会在这段窗口里暴露。
        ActorRuntimeTestSupport.sleepMillisUninterruptibly(200L);
        assertEquals("并发派发下 onDestroy 必须恰好一次", iterations, destroyCalls.get());
    }

    /**
     * D5：首次 passivation 失败 → 退避窗口内不重试（节流）→ 打开退避闸门后重试并成功。
     */
    @Test(timeout = 60_000L)
    public void shouldRetryFailedPassivationInsteadOfGivingUpOnce() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        RetryingEntry entry = new RetryingEntry(attempts);
        String actorId = MODULE + ":team:1";
        entry.dispatch(actorId);
        ActorRuntimeTestSupport.sleepMillisUninterruptibly(200L);

        ActorRuntime runtime = globalRuntime();
        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        Object mailbox = mailboxes.get(actorId);
        assertNotNull("邮箱应已创建", mailbox);
        // 观测面拆成协作者后，这条计数走的是"邮箱 → runtime → 观测面"的转发路径。
        // 基线要在卸载线程启动之前取（GLOBAL runtime 是进程共享的，别的用例也会累加）。
        long passivationFailuresBefore = runtime.stats().passivationFailures();

        // 卸载在另一个线程里跑（它内部会等 passivation 结果并重试）
        CompletableFuture<Integer> removed = new CompletableFuture<>();
        Thread unloader = new Thread(() -> {
            try {
                removed.complete(entry.shutdownModule());
            } catch (Throwable t) {
                removed.completeExceptionally(t);
            }
        });
        unloader.start();

        try {
            assertTrue("第一次 passivation 应已执行", waitUntil(() -> attempts.get() >= 1, 10L));
            assertTrue("passivation 失败必须计入运行态快照（观测面转发路径），实际增量="
                            + (runtime.stats().passivationFailures() - passivationFailuresBefore),
                    waitUntil(() -> runtime.stats().passivationFailures() > passivationFailuresBefore, 5L));
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(300L);
            assertEquals("退避窗口内不应重复 passivation（节流，而不是每 20ms 一次）", 1, attempts.get());

            // 打开退避闸门：卸载流程应重试、成功、并摘除邮箱
            ActorRuntimeTestSupport.clearPassivationBackoff(mailbox);
            assertTrue("失败后必须有重试机会（不是只给一次）", waitUntil(() -> attempts.get() >= 2, 10L));
            assertTrue("重试成功后邮箱应被摘除", waitUntil(() -> !mailboxes.containsKey(actorId), 10L));
            unloader.join(TimeUnit.SECONDS.toMillis(10L));
            assertEquals("卸载应报告摘除了 1 个邮箱", 1, removed.get(10L, TimeUnit.SECONDS).intValue());
        } finally {
            // 断言失败时也必须把卸载线程收干净：它还在跑 shutdownModule（摘邮箱、注销模块），
            // 而本类的用例共享 GLOBAL runtime —— 留一个在跑的卸载线程会污染下一条用例。
            // 实测（2026-09-28 敏感性验证）：本用例提前失败后，
            // 下一条 shouldRearmFinalPassivationAfterNewWorkArrives 跟着红，看起来像"缺陷影响了两条"。
            joinQuietly(unloader);
        }
    }

    /**
     * 等在跑的卸载线程收尾（不吞中断，不覆盖调用方正在抛的异常）。
     */
    private static void joinQuietly(Thread thread) {
        try {
            thread.join(TimeUnit.SECONDS.toMillis(10L));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * D6：最后一次 passivation 成功后又有新消息到达 → 该邮箱必须重新变成"需要保存"。
     * <p>
     * <b>为什么这里必须用"永不回收"策略</b>（这条踩过，且是偶发失败的真因）：
     * 最初用的是"空闲 1ms 即可回收"。那种策略下，一次被批准销毁的 passivation 收尾
     * （{@code finalizePassivation} → {@code tryRemoveMailbox} → {@code canRecycle}）
     * 会<b>立刻把邮箱摘掉</b>（{@code PendingPassivation.refreshesActivity()=false}，
     * 所以空闲时间从最后一条业务消息算起，早就超过 1ms）。
     * 邮箱一旦被摘除，本用例下面那次 {@code submit} 就会返回 {@code null}
     * —— 那是<b>文档化行为</b>（"邮箱已被回收，调用方需重新获取后重试"），不是缺陷。
     * <p>
     * 于是这条用例变成了"主线程轮询到'状态已保存'之后、能不能抢在摘除之前提交"的竞态：
     * 实测单跑 8/8 失败（日志里有 {@code recycle idle actor mailbox}），
     * 偶尔因为线程被调度延后而恰好通过 —— 那种"通过"没有任何意义。
     * <p>
     * 本用例要守的契约（"有新消息就必须重新变回需要保存"）<b>只在邮箱还活着时才有意义</b>，
     * 所以把回收关掉：{@code requestShutdownPassivation} 本来就不看生命周期策略
     * （它回答的是"进程/模块要退出了，有什么状态要落库"，与"该不该回收"是两回事），
     * 因此关掉回收不影响它投递 passivation，却让本用例变成确定性的。
     * "邮箱该不该被回收"由回收相关用例覆盖，不要混在一起测。
     */
    @Test(timeout = 60_000L)
    public void shouldRearmFinalPassivationAfterNewWorkArrives() throws Exception {
        AtomicInteger destroyCalls = new AtomicInteger();
        ActorRuntime runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 64, 256, 64);
        try {
            runtime.setMailboxConfigResolver(ActorRuntimeTestSupport.alwaysAliveResolver(
                    actorId -> new ManagedActor() {
                        @Override
                        public void onDestroy() {
                            destroyCalls.incrementAndGet();
                        }
                    }));
            String actorId = "passivationsemantics:test:rearm";
            CountDownLatch firstRan = new CountDownLatch(1);
            runtime.submitAction(actorId, actor -> firstRan.countDown(),
                    ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
            assertTrue("首条消息应执行", firstRan.await(10, TimeUnit.SECONDS));

            Object mailbox = ActorRuntimeTestSupport.mailboxMapOf(runtime).get(actorId);
            assertNotNull("邮箱应已创建", mailbox);

            assertTrue("首次请求应被投递", ActorRuntimeTestSupport.requestShutdownPassivation(mailbox));
            assertTrue("passivation 应执行并标记状态已保存",
                    waitUntil(() -> ActorRuntimeTestSupport.isStateMarkedSaved(mailbox), 10L));

            // 新消息到达 → 标记必须失效（新消息可能产生未保存的新状态）
            CountDownLatch secondRan = new CountDownLatch(1);
            Object future = ActorRuntimeTestSupport.submitViaMailbox(
                    mailbox, (ActorMessage<Object>) () -> {
                        secondRan.countDown();
                        return null;
                    });
            assertNotNull("新消息应被受理", future);
            assertTrue("新消息应执行", secondRan.await(10, TimeUnit.SECONDS));
            assertFalse("有新消息后不得再认为'状态已保存'",
                    ActorRuntimeTestSupport.isStateMarkedSaved(mailbox));

            // 再次请求必须重新投递（而不是"曾保存过就直接说不用了"）
            assertTrue("新消息到达后必须能再次投递最终 passivation",
                    ActorRuntimeTestSupport.requestShutdownPassivation(mailbox));
        } finally {
            ActorRuntimeTestSupport.shutdownQuietly(runtime);
        }
    }

    /**
     * D7（Phase 1 · 任务 1.1）：passivation 执行期间又有业务消息入队，则这次 passivation 之后消费该消息，
     * 不能再认为「状态已保存」—— 它保存的是那条消息<b>之前</b>的状态。
     * <p>
     * 修复前 {@code drainOneScheduleSlice} 只在 {@code passivationApproved} 为 true 时清标记、
     * 且<b>从不清</b> {@code stateSavedByPassivation}，于是「passivation 存了旧状态 → 随后消费业务消息
     * 改了内存状态」之后仍被判「已保存」，关服/卸载会把这次变更静默丢掉。
     * <p>
     * 我用「onPassivate 阻塞 → 期间投递业务消息 → 再放行」制造出确定的 {@code [PendingPassivation, M1]}
     * 顺序，不依赖调度快慢；分别覆盖同一时间片（{@code maxMessagesPerSchedule=64}）与跨时间片（=1）两条路径。
     */
    @Test(timeout = 120_000L)
    public void shouldNotMarkStateSavedWhenBusinessMessageFollowsPassivation() throws Exception {
        assertNewWorkAfterPassivationIsNotMarkedSaved(64);
        assertNewWorkAfterPassivationIsNotMarkedSaved(1);
    }

    private void assertNewWorkAfterPassivationIsNotMarkedSaved(int maxMessagesPerSchedule) throws Exception {
        List<Integer> savedStates = new CopyOnWriteArrayList<>();
        CountDownLatch passivationEntered = new CountDownLatch(1);
        CountDownLatch allowPassivation = new CountDownLatch(1);
        AtomicBoolean firstPassivation = new AtomicBoolean(true);
        CountDownLatch firstRan = new CountDownLatch(1);
        CountDownLatch secondRan = new CountDownLatch(1);
        StatefulCounterActor actor = new StatefulCounterActor(
                savedStates, passivationEntered, allowPassivation, firstPassivation);

        ActorRuntime runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, maxMessagesPerSchedule, 256, 64);
        try {
            runtime.setMailboxConfigResolver(ActorRuntimeTestSupport.alwaysAliveResolver(actorId -> actor));
            String actorId = "passivationsemantics:test:followup" + maxMessagesPerSchedule;
            runtime.submitAction(actorId, a -> {
                ((StatefulCounterActor) a).setState(1);
                firstRan.countDown();
            }, ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
            assertTrue("初始化消息应执行", firstRan.await(10, TimeUnit.SECONDS));

            Object mailbox = ActorRuntimeTestSupport.mailboxMapOf(runtime).get(actorId);
            assertNotNull("邮箱应已创建", mailbox);

            // 投递 passivation；它进入 onPassivate 后阻塞，保证随后那条业务消息排在它「之后」。
            assertTrue("首次最终 passivation 应被投递",
                    ActorRuntimeTestSupport.requestShutdownPassivation(mailbox));
            assertTrue("passivation 应进入 onPassivate", passivationEntered.await(10, TimeUnit.SECONDS));

            // 此时 passivation 正在执行、队列为空：投一条业务消息排在它之后（同 actor 串行保证先 passivation 后消息）。
            runtime.submitAction(actorId, a -> {
                ((StatefulCounterActor) a).setState(2);
                secondRan.countDown();
            }, ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);

            // 放行 passivation：它保存了 state=1，但队列里已有 M1（会改成 2）→ 不得标「已保存」。
            allowPassivation.countDown();
            assertTrue("排在 passivation 之后的业务消息应执行", secondRan.await(10, TimeUnit.SECONDS));

            assertFalse("passivation 之后又消费了业务消息时，不得再认为'状态已保存'（会丢这条消息的变更）："
                    + "maxMessagesPerSchedule=" + maxMessagesPerSchedule, 
                    ActorRuntimeTestSupport.isStateMarkedSaved(mailbox));

            // 再次投递必须能保存「最新」状态（2），而不是因为「曾保存过」被跳过。
            assertTrue("新消息之后必须能再次投递并保存最新状态", waitUntil(() -> {
                ActorRuntimeTestSupport.requestShutdownPassivation(mailbox);
                return savedStates.size() >= 2;
            }, 10L));
            assertEquals("最后一次落库的应是 M1 之后的状态", 2, savedStates.get(savedStates.size() - 1).intValue());
        } finally {
            ActorRuntimeTestSupport.shutdownQuietly(runtime);
        }
    }

    /**
     * 可记录「每次 passivation 保存的状态快照」的有状态 actor；首次 passivation 会阻塞到用例放行，
     * 用来制造「passivation 执行期间业务消息入队」的确定顺序。
     */
    private static final class StatefulCounterActor extends ManagedActor {
        private final List<Integer> savedStates;
        private final CountDownLatch passivationEntered;
        private final CountDownLatch allowPassivation;
        private final AtomicBoolean firstPassivation;
        private int state;

        private StatefulCounterActor(
                List<Integer> savedStates,
                CountDownLatch passivationEntered,
                CountDownLatch allowPassivation,
                AtomicBoolean firstPassivation
        ) {
            this.savedStates = savedStates;
            this.passivationEntered = passivationEntered;
            this.allowPassivation = allowPassivation;
            this.firstPassivation = firstPassivation;
        }

        private void setState(int newState) {
            this.state = newState;
        }

        @Override
        public PassivationOutcome onPassivate() {
            if (firstPassivation.compareAndSet(true, false)) {
                passivationEntered.countDown();
                try {
                    // 等用例把业务消息投进来再放行；即便用例失败也留个上界，不要永久卡住 executor。
                    allowPassivation.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            savedStates.add(state);
            return PassivationOutcome.DESTROY;
        }
    }

    private static ActorRuntime globalRuntime() {
        ActorRuntime runtime = ActorRuntimeTestSupport.runtimesOf(ActorManager.INSTANCE).get(ActorRuntimeProfile.GLOBAL);
        assertNotNull("GLOBAL runtime 应存在", runtime);
        return runtime;
    }

    private static boolean waitUntil(java.util.function.BooleanSupplier condition, long seconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(20L);
        }
        return condition.getAsBoolean();
    }

    /**
     * 首次 passivation 失败、之后成功的入口（模拟落库瞬时故障）。
     */
    private static final class RetryingEntry extends StatefulModuleActorEntry<ManagedActor> {
        private final AtomicInteger attempts;

        private RetryingEntry(AtomicInteger attempts) {
            super(MODULE, ActorRuntimeProfile.GLOBAL, ManagedActor.class, 2);
            this.attempts = attempts;
        }

        private void dispatch(String actorId) {
            submitActorCritical(ActorKey.decode(actorId), actor -> {
            });
        }

        @Override
        protected ManagedActor createActor(ActorKey actorKey) {
            return new ManagedActor() {
                @Override
                public PassivationOutcome onPassivate() {
                    int attempt = attempts.incrementAndGet();
                    return attempt == 1 ? PassivationOutcome.RETRY_LATER : PassivationOutcome.DESTROY;
                }
            };
        }
    }
}
