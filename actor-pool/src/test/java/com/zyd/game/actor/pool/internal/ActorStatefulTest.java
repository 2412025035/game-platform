package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorFactory;
import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorMessage;
import com.zyd.game.actor.pool.ActorMessageLevel;
import com.zyd.game.actor.pool.ActorShutdownDisposition;
import com.zyd.game.actor.pool.ActorTask;
import com.zyd.game.actor.pool.ManagedActor;
import com.zyd.game.actor.pool.PassivationOutcome;

import org.junit.After;
import org.junit.Test;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * 有状态 Actor（{@link ManagedActor}）的语义回归用例。
 * <p>
 * 我把这些用例收在同一个类里，是因为它们守着同一条不变量：<b>状态只在邮箱的单线程上下文里被改</b>。
 * 覆盖：懒创建 exactly-once、状态串行访问、passivation 的 DESTROY/RETRY_LATER 两条路径、
 * passivation 期间新消息取消销毁、onCreate 失败后的恢复、状态逃逸护栏、无状态 actor 零开销。
 * <p>
 * 我特意把“无状态 actor 零开销”也放进来：它是“有状态路径没被误开”的反向证据 ——
 * 只测有状态的话，某天所有 actor 都被当成有状态处理，这里的用例依然全绿。
 */
public class ActorStatefulTest {
    private static final String MODULE = "statefultest";

    private ActorRuntime runtime;

    @After
    public void tearDown() {
        ActorRuntimeTestSupport.shutdownQuietly(runtime);
        runtime = null;
    }

    /**
     * 我让多个线程同时首次提交，断言业务 actor 只被创建一次。
     * 判据我选“工厂调用次数 == 1”，而不是“拿到的实例相同”：后者在两次创建都成功时也可能为真
     * （后创建覆盖前者），只有计数能证明 exactly-once。
     */
    @Test(timeout = 60_000L)
    public void shouldCreateActorExactlyOnceUnderConcurrentSubmit() throws Exception {
        AtomicInteger created = new AtomicInteger();
        AtomicInteger onCreateCalls = new AtomicInteger();
        runtime = newStatefulRuntime(actorId -> new CountActor(created, onCreateCalls));
        String actorId = key(1L);

        int threads = 8;
        int perThread = 50;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < perThread; i++) {
                    runtime.submitAction(actorId, actor -> ((CountActor) actor).increment(),
                            ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
                }
                finished.countDown();
            }).start();
        }
        start.countDown();
        assertTrue(finished.await(30, TimeUnit.SECONDS));

        Integer total = runtime.submitQuery(actorId, actor -> ((CountActor) actor).count(),
                ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME)
                .get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertEquals("所有操作都必须落到同一个 actor 上", threads * perThread, total.intValue());
        assertEquals("业务 actor 只允许创建一次", 1, created.get());
        assertEquals("onCreate 只允许调用一次", 1, onCreateCalls.get());
    }

    /**
     * 我并发提交大量计数消息，断言一条都不丢。
     * 这个用例的价值在于“业务侧一行锁都没写”：它变红说明框架的串行化被破坏了，而不是业务忘了加锁。
     */
    @Test(timeout = 60_000L)
    public void shouldSerializeStateMutationWithoutBusinessLocks() throws Exception {
        AtomicInteger created = new AtomicInteger();
        AtomicInteger onCreateCalls = new AtomicInteger();
        runtime = newStatefulRuntime(actorId -> new CountActor(created, onCreateCalls));
        String actorId = key(2L);

        int total = 2_000;
        CountDownLatch finished = new CountDownLatch(4);
        for (int t = 0; t < 4; t++) {
            new Thread(() -> {
                for (int i = 0; i < total / 4; i++) {
                    runtime.submitAction(actorId, actor -> ((CountActor) actor).incrementSlowly(),
                            ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
                }
                finished.countDown();
            }).start();
        }
        assertTrue(finished.await(30, TimeUnit.SECONDS));

        Integer count = runtime.submitQuery(actorId, actor -> ((CountActor) actor).count(),
                ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME)
                .get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals("串行执行下计数不允许丢失", total, count.intValue());
    }

    /**
     * 我让 passivation 返回 DESTROY，断言顺序是“状态先落库、再摘除、最后回调 onDestroy”。
     * 顺序就是这条用例的全部意义：反过来的话，onDestroy 里释放掉的资源会在落库时被用到。
     */
    @Test(timeout = 60_000L)
    public void shouldPassivateThenRemoveAndNotifyDestroy() throws Exception {
        PersistActor.saved = null;
        PersistActor.destroyed = new CountDownLatch(1);
        PassivationOutcome persistOutcome = PassivationOutcome.DESTROY;
        runtime = newStatefulRuntime(actorId -> new PersistActor(persistOutcome));
        String actorId = key(3L);

        runtime.submitAction(actorId, actor -> ((PersistActor) actor).setValue(42),
                ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
        barrier(actorId);
        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        assertNotNull("提交后邮箱应存在", mailboxes.get(actorId));

        // 空闲 1ms 策略 → 很快触发 passivation 与摘除。
        assertTrue("passivation 后邮箱必须被摘除", waitUntilRemoved(mailboxes, actorId, 20L));
        assertTrue("onDestroy 必须被回调", PersistActor.destroyed.await(5, TimeUnit.SECONDS));
        assertEquals("onPassivate 必须把状态落库", Integer.valueOf(42), PersistActor.saved);
    }

    /**
     * 我让 passivation 返回 RETRY_LATER，断言状态保留、邮箱不被摘除，并且退避后确实重试。
     */
    @Test(timeout = 60_000L)
    public void shouldKeepActorWhenPassivationRequestsRetry() throws Exception {
        PersistActor.saved = null;
        PersistActor.destroyed = new CountDownLatch(1);
        AtomicInteger passivateCalls = new AtomicInteger();
        // 第一次 RETRY_LATER，之后 DESTROY：验证“失败会重试，重试成功后才会销毁”。
        runtime = newStatefulRuntime(actorId -> new PersistActor(() ->
                passivateCalls.incrementAndGet() < 2
                        ? PassivationOutcome.RETRY_LATER
                        : PassivationOutcome.DESTROY));
        String actorId = key(4L);

        runtime.submitAction(actorId, actor -> ((PersistActor) actor).setValue(7),
                ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
        barrier(actorId);
        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        Object mailbox = mailboxes.get(actorId);
        assertNotNull(mailbox);

        // 等第一次 passivation 完成并返回 RETRY_LATER。
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (passivateCalls.get() < 1 && System.nanoTime() < deadline) {
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(20L);
        }
        assertEquals("第一次 passivation 应已执行", 1, passivateCalls.get());
        assertNotNull("RETRY_LATER 时邮箱不得被摘除", mailboxes.get(actorId));
        assertSame("状态实例必须保留", mailbox, mailboxes.get(actorId));
        assertTrue("失败次数应被记录", ActorRuntimeTestSupport.passivationFailuresOf(mailbox) >= 1);

        // 跳过真实退避（否则用例要等 5s）：清零退避门槛后等待重试成功。
        ActorRuntimeTestSupport.clearPassivationBackoff(mailbox);
        assertTrue("退避期满后重试成功并摘除", waitUntilRemoved(mailboxes, actorId, 20L));
        assertTrue("重试成功后会回调 onDestroy", PersistActor.destroyed.await(5, TimeUnit.SECONDS));
        assertEquals("状态最终被落库", Integer.valueOf(7), PersistActor.saved);
    }

    /**
     * 我在 passivation 执行期间再投一条消息，断言销毁被取消、状态继续可用。
     * 这条路径最容易写成竞态：判据必须是“新消息被受理且 actor 实例没变”，
     * 只看“没有异常”抓不到“状态被存了一半”。
     */
    @Test(timeout = 60_000L)
    public void shouldCancelDestructionWhenNewMessageArrivesDuringPassivation() throws Exception {
        CountDownLatch passivationEntered = new CountDownLatch(1);
        CountDownLatch releasePassivation = new CountDownLatch(1);
        AtomicInteger destroyCalls = new AtomicInteger();
        runtime = newStatefulRuntime(actorId -> new BlockingPassivateActor(
                passivationEntered, releasePassivation, destroyCalls));
        String actorId = key(5L);

        runtime.submitAction(actorId, actor -> ((BlockingPassivateActor) actor).setValue(1),
                ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
        barrier(actorId);
        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        assertTrue("应进入 passivation 回调", passivationEntered.await(20, TimeUnit.SECONDS));

        // passivation 尚未返回时投递新消息。
        runtime.submitAction(actorId, actor -> ((BlockingPassivateActor) actor).setValue(99),
                ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
        releasePassivation.countDown();

        Integer value = runtime.submitQuery(actorId, actor -> ((BlockingPassivateActor) actor).value(),
                ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME)
                .get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals("新消息必须被串行执行，状态不被销毁", 99, value.intValue());
        assertFalse("销毁必须被取消", destroyCalls.get() > 0);
    }

    /**
     * 我让 onCreate 抛异常：断言该条消息失败、状态保持未创建，后续消息重新创建并成功。
     * 关键是“状态保持未创建”——如果失败后仍把实例登记上去，后续消息会拿到一个半初始化的对象，
     * 而那种对象往往能跑完不报错，问题只在很久以后才炸。
     */
    @Test(timeout = 60_000L)
    public void shouldRecoverFromOnCreateFailure() throws Exception {
        AtomicInteger creations = new AtomicInteger();
        AtomicInteger onCreateAttempts = new AtomicInteger();
        runtime = newStatefulRuntime(actorId -> new FailingOnceActor(creations, onCreateAttempts));
        String actorId = key(6L);

        CompletableFuture<Integer> first = runtime.submitQuery(actorId, actor -> ((FailingOnceActor) actor).value(),
                ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
        try {
            // 失败是异步发生的，必须等待执行结果而不是立刻检查。
            first.get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertTrue("onCreate 失败时该消息必须异常完成", false);
        } catch (java.util.concurrent.ExecutionException expected) {
            assertTrue("失败原因是 onCreate 异常",
                    expected.getCause() instanceof IllegalStateException);
        }

        Integer second = runtime.submitQuery(actorId, actor -> ((FailingOnceActor) actor).value(),
                ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME)
                .get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals("后续消息必须重新创建并成功, creations=" + creations.get()
                + ", attempts=" + onCreateAttempts.get(), 123, second.intValue());
        assertTrue("失败后应重新尝试创建, creations=" + creations.get()
                + ", attempts=" + onCreateAttempts.get(), creations.get() >= 2);
    }

    /**
     * 我让查询把 actor 自身返回出去，断言用例仍能正常完成（框架会记录错误日志）。
     * 我在这里不断言日志：日志走异步 appender，抓不稳；这条用例只守“护栏不把正常路径一起打死”。
     */
    @Test(timeout = 60_000L)
    public void shouldCompleteQueryEvenWhenStateEscapes() throws Exception {
        runtime = newStatefulRuntime(actorId -> new CountActor(new AtomicInteger(), new AtomicInteger()));
        String actorId = key(7L);

        ManagedActor escaped = runtime.submitQuery(actorId, actor -> actor,
                ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME)
                .get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertNotNull("逃逸的实例被返回（框架只告警不阻断）", escaped);
    }

    /**
     * 无状态 actor（未绑定工厂）：我断言回收时直接摘除，不产生任何 passivation。
     * 这是“有状态路径没被误开”的反向证据 —— 少了它，把无状态也走一遍 passivation 的改动不会被任何用例发现。
     */
    @Test(timeout = 60_000L)
    public void shouldRemoveStatelessActorWithoutPassivation() throws Exception {
        runtime = ActorRuntimeTestSupport.newRecyclableRuntime(4, 1024, null);
        String actorId = key(8L);

        runtime.submit(actorId, (ActorTask) () -> {
        });
        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        Object mailbox = mailboxes.get(actorId);
        assertNotNull(mailbox);
        assertNull("无状态邮箱不持有业务 actor", ActorRuntimeTestSupport.actorOf(mailbox));
        assertTrue("无状态邮箱应被直接摘除", waitUntilRemoved(mailboxes, actorId, 20L));
    }

    /**
     * 懒创建时机 + 实例承载位置：
     * <ul>
     *   <li>我让建邮箱本身<b>不</b>创建 actor（工厂不被调用，mailbox 的 actor 字段为 null）；</li>
     *   <li>只有“需要 actor 的消息”被执行时才创建，且<b>实例就挂在该 actor 的 mailbox 上</b>
     *       —— 位置是我挑的：它随 mailbox 一起被回收，runtime 因此不必再维护一张 actor 表，
     *       也就没有“表和邮箱谁先回收”这一类竞态。</li>
     * </ul>
     */
    @Test(timeout = 60_000L)
    public void shouldCreateActorLazilyAndHoldItInMailbox() throws Exception {
        AtomicInteger created = new AtomicInteger();
        AtomicInteger onCreateCalls = new AtomicInteger();
        // 用"永不回收"策略：本用例断言的是"actor 实例是否还挂在同一个邮箱上"，
        // 邮箱一旦被回收（摘除时会 detachActor）这些断言就会因为"对象没了"而失败 ——
        // 那测的是回收时机，不是本用例要测的"懒创建 + 实例挂在邮箱上"。
        // 注意：这里过去写的是 idleRecyclableResolver（开启回收），与本注释的意图相反，
        // 属于"注释说了不回收、代码却在回收"的隐性竞态（回收扫描周期 1s 级别，偶发）。
        runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 64, 256, 1024);
        runtime.setMailboxConfigResolver(
                ActorRuntimeTestSupport.alwaysAliveResolver(actorId -> new CountActor(created, onCreateCalls)));
        String actorId = key(9L);

        // 1) 无状态提交：只建邮箱，不创建 actor（用有返回值的无状态消息，便于同步等待）
        runtime.submit(actorId, (ActorMessage<Void>) () -> null)
                .get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        Object mailbox = ActorRuntimeTestSupport.mailboxMapOf(runtime).get(actorId);
        assertNotNull("无状态提交也应建立邮箱", mailbox);
        assertEquals("提交无状态消息不应创建 actor", 0, created.get());
        assertNull("此时 mailbox 内还没有 actor 实例", ActorRuntimeTestSupport.actorOf(mailbox));

        // 2) 有状态提交：此刻才创建，并挂到同一个 mailbox 上
        runtime.submitAction(actorId, actor -> ((CountActor) actor).increment(),
                ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
        barrier(actorId);
        assertEquals("有状态消息执行时才创建 actor", 1, created.get());
        assertEquals("onCreate 只调用一次", 1, onCreateCalls.get());
        Object actorInMailbox = ActorRuntimeTestSupport.actorOf(mailbox);
        assertNotNull("actor 实例必须挂在该 actor 的 mailbox 上", actorInMailbox);

        // 3) 再来一条有状态消息：必须复用同一实例（不会重建）
        runtime.submitAction(actorId, actor -> ((CountActor) actor).increment(),
                ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
        barrier(actorId);
        assertEquals("actor 只创建一次", 1, created.get());
        assertNotNull("实例仍然挂在邮箱上", ActorRuntimeTestSupport.actorOf(mailbox));
    }

    private static String key(long id) {
        return ActorKey.of(MODULE, "team", id).encode();
    }

    /**
     * 同步屏障：我借查询型消息排在目标 actor 队列里，它完成即表示之前提交的操作都已执行。
     * 用它而不是 sleep —— sleep 断言的是“机器够快”，屏障断言的是“顺序”。
     */
    private void barrier(String actorId) throws Exception {
        runtime.submitQuery(actorId, actor -> null,
                        ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME)
                .get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private static ActorRuntime newStatefulRuntime(ActorFactory<?> factory) {
        return ActorRuntimeTestSupport.newRecyclableRuntime(4, 1024, factory);
    }

    private static boolean waitUntilRemoved(Map<String, Object> mailboxes, String actorId, long seconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            if (!mailboxes.containsKey(actorId)) {
                return true;
            }
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(20L);
        }
        return false;
    }

    /**
     * 计数据 actor：内部属性由框架串行保护，所以业务侧我不加任何锁。
     */
    private static final class CountActor extends ManagedActor {
        private final AtomicInteger creations;
        private final AtomicInteger onCreateCalls;
        private int count;

        private CountActor(AtomicInteger creations, AtomicInteger onCreateCalls) {
            this.creations = creations;
            this.onCreateCalls = onCreateCalls;
            creations.incrementAndGet();
        }

        @Override
        public void onCreate() {
            onCreateCalls.incrementAndGet();
        }

        private void increment() {
            count++;
        }

        private void incrementSlowly() {
            int current = count;
            Thread.onSpinWait();
            count = current + 1;
        }

        private int count() {
            return count;
        }
    }

    /**
     * 需要保留状态的 actor：onPassivate 落库，onDestroy 释放资源。
     */
    private static final class PersistActor extends ManagedActor {
        private static volatile Integer saved;
        private static volatile CountDownLatch destroyed;
        private final java.util.function.Supplier<PassivationOutcome> outcome;
        private int value;

        private PersistActor(PassivationOutcome outcome) {
            this(() -> outcome);
        }

        private PersistActor(java.util.function.Supplier<PassivationOutcome> outcome) {
            this.outcome = outcome;
        }

        private void setValue(int value) {
            this.value = value;
        }

        @Override
        public PassivationOutcome onPassivate() {
            PassivationOutcome resolved = outcome.get();
            if (resolved == PassivationOutcome.DESTROY) {
                saved = value;
            }
            return resolved;
        }

        @Override
        public void onDestroy() {
            CountDownLatch latch = destroyed;
            if (latch != null) {
                latch.countDown();
            }
        }
    }

    /**
     * passivation 期间阻塞的 actor：第一次 passivation 返回 DESTROY（用于验证"新消息到达取消销毁"），
     * 之后返回 RETRY_LATER 以免用例期间被再次销毁。
     */
    private static final class BlockingPassivateActor extends ManagedActor {
        private final CountDownLatch entered;
        private final CountDownLatch release;
        private final AtomicInteger destroyCalls;
        private final AtomicInteger passivateCalls = new AtomicInteger();
        private int value;

        private BlockingPassivateActor(CountDownLatch entered, CountDownLatch release, AtomicInteger destroyCalls) {
            this.entered = entered;
            this.release = release;
            this.destroyCalls = destroyCalls;
        }

        private void setValue(int value) {
            this.value = value;
        }

        private int value() {
            return value;
        }

        @Override
        public PassivationOutcome onPassivate() {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return passivateCalls.incrementAndGet() == 1
                    ? PassivationOutcome.DESTROY
                    : PassivationOutcome.RETRY_LATER;
        }

        @Override
        public void onDestroy() {
            destroyCalls.incrementAndGet();
        }
    }

    /**
     * 首次 onCreate 失败的 actor（失败标记跨实例共享，保证"重试创建后成功"）。
     */
    private static final class FailingOnceActor extends ManagedActor {
        private final AtomicInteger creations;
        private final AtomicInteger onCreateAttempts;

        private FailingOnceActor(AtomicInteger creations, AtomicInteger onCreateAttempts) {
            this.creations = creations;
            this.onCreateAttempts = onCreateAttempts;
            creations.incrementAndGet();
        }

        @Override
        public void onCreate() {
            if (onCreateAttempts.incrementAndGet() == 1) {
                throw new IllegalStateException("simulated onCreate failure");
            }
        }

        private int value() {
            return 123;
        }
    }
}
