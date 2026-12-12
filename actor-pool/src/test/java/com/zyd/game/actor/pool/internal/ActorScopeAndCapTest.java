package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorEntryTestAccess;
import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorLane;
import com.zyd.game.actor.pool.ActorScope;
import com.zyd.game.actor.pool.ActorShutdownDisposition;
import com.zyd.game.actor.pool.ActorTypeEntry;
import org.junit.Test;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 归属域（ActorScope）与类型 cap 的边界用例。
 * <p>
 * 守五件事：scope 只能在创建时解析一次、closeScope 会摘掉该域全部 actor 且索引不留残余、
 * closing 期间拒绝复活、超时如实报告且不留 closing 标记、类型 cap 的预算校验与
 * 「未配置的 <Type> 启动期失败」。
 */
public class ActorScopeAndCapTest {

    private static final ActorScope UNIT_7 = new ActorScope("unit", 7);

    @Test
    public void scopeKindMustNotBeBlankOrContainSeparator() {
        expectIllegalArgument(() -> new ActorScope("", 1));
        expectIllegalArgument(() -> new ActorScope("  ", 1));
        expectIllegalArgument(() -> new ActorScope("unit:7", 1));
    }

    private static void expectIllegalArgument(Runnable action) {
        try {
            action.run();
            throw new AssertionError("应当抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }

    @Test
    public void scopeIndexTracksRegistersAndCleansUp() {
        ActorScopeIndex index = new ActorScopeIndex();
        index.register("t:main:1", UNIT_7);
        index.register("t:main:2", UNIT_7);
        index.register("t:main:3", new ActorScope("unit", 8));

        assertEquals(2, index.snapshot(UNIT_7).size());
        assertEquals(3, index.actorCount());

        index.unregister("t:main:1");
        assertEquals(1, index.snapshot(UNIT_7).size());

        index.markClosing(UNIT_7);
        assertTrue(index.isClosing(UNIT_7));
        index.clearClosing(UNIT_7);
        assertFalse(index.isClosing(UNIT_7));
    }

    /**
     * scope 只在创建时解析一次：后续提交不再调用 scopeOf。
     */
    @Test(timeout = 30_000L)
    public void scopeOfIsResolvedOnceAtCreate() throws Exception {
        ScopeCountingEntry entry = new ScopeCountingEntry();
        ActorKey key = ActorKey.of(ScopeCountingEntry.TYPE, "main", 1);

        ActorEntryTestAccess.invoke(entry, key, () -> 1).get(10, TimeUnit.SECONDS);
        ActorEntryTestAccess.invoke(entry, key, () -> 2).get(10, TimeUnit.SECONDS);
        ActorEntryTestAccess.invoke(entry, key, () -> 3).get(10, TimeUnit.SECONDS);

        assertEquals("scopeOf 只应在首次创建邮箱时调用一次", 1, entry.scopeCalls.get());
    }

    /**
     * closeScope 必须摘掉该域<b>全部</b> actor，而不是摘掉第一个就返回。
     */
    @Test(timeout = 30_000L)
    public void closeScopeRemovesAllActorsOfScope() throws Exception {
        ActorRuntime runtime = runtimeOfNormalLane();
        drainUnit7(runtime);

        ScopeCloseEntry entry = new ScopeCloseEntry();
        ActorKey first = ActorKey.of(ScopeCloseEntry.TYPE, "main", 1);
        ActorKey second = ActorKey.of(ScopeCloseEntry.TYPE, "main", 2);
        ActorEntryTestAccess.invoke(entry, first, () -> 1).get(10, TimeUnit.SECONDS);
        ActorEntryTestAccess.invoke(entry, second, () -> 2).get(10, TimeUnit.SECONDS);
        assertEquals(2, runtime.scopeIndex().snapshot(UNIT_7).size());

        int removed = ActorManager.INSTANCE.closeScope(UNIT_7, ActorShutdownDisposition.MUST_CONSUME, 5_000L)
                .get(15, TimeUnit.SECONDS);
        assertEquals("closeScope 必须摘除该域全部 actor（只摘第一个会让返回值停在 1）", 2, removed);
    }

    /**
     * 摘除后索引不留残余：摘除路径必须走 {@code unregister}，索引总数按摘除数下降。
     */
    @Test(timeout = 30_000L)
    public void closeScopeKeepsIndexCleanAfterRemoval() throws Exception {
        ActorRuntime runtime = runtimeOfNormalLane();
        drainUnit7(runtime);

        ScopeCloseEntry entry = new ScopeCloseEntry();
        ActorKey first = ActorKey.of(ScopeCloseEntry.TYPE, "main", 11);
        ActorKey second = ActorKey.of(ScopeCloseEntry.TYPE, "main", 12);
        ActorEntryTestAccess.invoke(entry, first, () -> 1).get(10, TimeUnit.SECONDS);
        ActorEntryTestAccess.invoke(entry, second, () -> 2).get(10, TimeUnit.SECONDS);
        int before = runtime.scopeIndex().actorCount();

        int removed = ActorManager.INSTANCE.closeScope(UNIT_7, ActorShutdownDisposition.MUST_CONSUME, 5_000L)
                .get(15, TimeUnit.SECONDS);
        assertEquals(2, removed);
        assertTrue("摘除后该域索引必须为空（摘除不调 unregister 会留下残余）",
                runtime.scopeIndex().snapshot(UNIT_7).isEmpty());
        assertEquals("索引总数必须恰好按摘除数下降（多降说明误删了别的域）", before - 2,
                runtime.scopeIndex().actorCount());
    }

    /**
     * closing 期间拒绝复活：新建该域的 actor 必须被拒，已在索引里的 actor 仍可投递。
     */
    @Test(timeout = 30_000L)
    public void closeScopeRejectsNewActorWhileClosing() throws Exception {
        ActorRuntime runtime = runtimeOfNormalLane();
        ScopeCloseEntry entry = new ScopeCloseEntry();
        ActorKey alive = ActorKey.of(ScopeCloseEntry.TYPE, "main", 21);
        ActorEntryTestAccess.invoke(entry, alive, () -> 1).get(10, TimeUnit.SECONDS);

        runtime.scopeIndex().markClosing(UNIT_7);
        try {
            // closing 只挡「新建」，不挡「把已有消息收尾」：否则 closeScope 自己投的排空消息也会被拒。
            runtime.submit(alive.encode(), () -> { }, ActorShutdownDisposition.MUST_CONSUME);

            boolean rejected = false;
            try {
                runtime.submit(ActorKey.of(ScopeCloseEntry.TYPE, "main", 22).encode(), () -> { },
                        ActorShutdownDisposition.MUST_CONSUME);
            } catch (RejectedExecutionException expected) {
                rejected = true;
                assertTrue("拒绝原因必须点明 scope closing：" + expected.getMessage(),
                        expected.getMessage().contains("closing"));
            }
            assertTrue("closing 期间新建该域的 actor 必须被拒绝（否则刚摘掉的域会被新 actor 复活）", rejected);
        } finally {
            runtime.scopeIndex().clearClosing(UNIT_7);
        }
    }

    /**
     * closeScope 超时必须<b>如实报告</b>（返回已摘除数 —— 本例为 0），且不留下 closing 标记。
     *
     * <p><b>为什么这条不能省</b>：失败语义是「超时的 actor 不摘除 + 记 WARN」，但只看返回值的
     * 调用方分不清「全摘掉了」与「一个都没摘」—— 两种情况都可能是小整数。只有把
     * 「请求数 &gt; 返回值 + 索引仍留着该 actor」两条一起钉住，才能证明它没有静默假装成功。
     * 留下 closing 标记更糟：该域之后再也建不出 actor（永久拒绝，且没有任何计数会报出来）。
     *
     * <p>敏感性（实测过）：把 {@code closeScope} 的 finally 里 {@code clearClosing} 删掉 →
     * {@link #closeScopeReportsTimeout()} 的 closing 断言变红；把 {@code removed} 改成
     * 「请求数」而不是实际摘除数 → 返回值断言变红。
     */
    @Test(timeout = 30_000L)
    public void closeScopeReportsTimeout() throws Exception {
        ActorRuntime runtime = runtimeOfNormalLane();
        // 独立 scope：与 UNIT_7 上的其它用例互不影响（它们在同 JVM 里共享 runtime）。
        TimeoutScopeEntry entry = new TimeoutScopeEntry();
        ActorKey key = ActorKey.of(TimeoutScopeEntry.TYPE, "main", 1);
        ActorEntryTestAccess.invoke(entry, key, () -> 1).get(10, TimeUnit.SECONDS);
        assertEquals("前置条件：该域应有 1 个 actor", 1,
                runtime.scopeIndex().snapshot(TimeoutScopeEntry.SCOPE).size());

        // 用一条 3s 的长任务占住邮箱，再给 closeScope 50ms 超时：它必然等不到「邮箱空闲」。
        CompletableFuture<Integer> blocker = ActorEntryTestAccess.invoke(entry, key, () -> {
            sleepQuietly(3_000L);
            return 2;
        });

        int removed = ActorManager.INSTANCE
                .closeScope(TimeoutScopeEntry.SCOPE, ActorShutdownDisposition.MUST_CONSUME, 50L)
                .get(20, TimeUnit.SECONDS);
        assertEquals("超时的 actor 不摘除：必须返回实际摘除数 0，不能假装成功", 0, removed);
        assertFalse("超时后必须清掉 closing（否则该域永久建不出 actor）",
                runtime.scopeIndex().isClosing(TimeoutScopeEntry.SCOPE));
        assertEquals("超时的 actor 必须仍在索引里（没摘邮箱就不能摘索引）", 1,
                runtime.scopeIndex().snapshot(TimeoutScopeEntry.SCOPE).size());

        // 收尾：等长任务跑完再正经排空一次，别把「忙邮箱」留给同 JVM 的其它用例。
        blocker.get(10, TimeUnit.SECONDS);
        assertEquals("排空后应能摘除", 1, (int) ActorManager.INSTANCE
                .closeScope(TimeoutScopeEntry.SCOPE, ActorShutdownDisposition.MUST_CONSUME, 5_000L)
                .get(20, TimeUnit.SECONDS));
        assertTrue("摘除后索引必须为空",
                runtime.scopeIndex().snapshot(TimeoutScopeEntry.SCOPE).isEmpty());
    }

    /** 在当前线程睡一会儿；中断时恢复标记（用例里只用于「故意占住邮箱」）。 */
    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 取 NORMAL lane 的 runtime（多条用例共用）。 */
    private static ActorRuntime runtimeOfNormalLane() {
        return ActorRuntimeTestSupport.runtimesOf(ActorManager.INSTANCE).get(ActorLane.NORMAL);
    }

    /** 先摘掉同 JVM 里别的用例遗留的 UNIT_7 actor，让后面的计数是确定的。 */
    private static void drainUnit7(ActorRuntime runtime) throws Exception {
        ActorManager.INSTANCE.closeScope(UNIT_7, ActorShutdownDisposition.MUST_CONSUME, 5_000L)
                .get(15, TimeUnit.SECONDS);
        assertTrue("drain 之后 UNIT_7 不应再有 actor", runtime.scopeIndex().snapshot(UNIT_7).isEmpty());
    }


    /**
     * 不声明 cap 的新类型可以直接创建 actor（共享 lane 窗口，零配置）。
     */
    @Test(timeout = 30_000L)
    public void newTypeNeedsNoConfig() throws Exception {
        NoCapEntry entry = new NoCapEntry();
        int value = ActorEntryTestAccess.invoke(entry, ActorKey.of(NoCapEntry.TYPE, "main", 1), () -> 42)
                .get(10, TimeUnit.SECONDS);
        assertEquals(42, value);
    }

    /**
     * Σ(cap) 超过 lane 窗口必须登记期失败。
     */
    @Test
    public void typeCapsMustFitLaneBudget() {
        TypeRegistry registry = new TypeRegistry();
        TypeRegistry.WindowResolver windows = lane -> 10;
        registry.registerType("a", ActorLane.NORMAL, id -> com.zyd.game.actor.pool.ActorMailboxConfig.DEFAULT,
                key -> null, EntryA.class, (type, lane) -> { });
        registry.registerType("b", ActorLane.NORMAL, id -> com.zyd.game.actor.pool.ActorMailboxConfig.DEFAULT,
                key -> null, EntryB.class, (type, lane) -> { });
        TypePermitGate first = registry.typePermit("a", 6, windows);
        assertEquals(6, first.maxConcurrentTasks());
        boolean rejected = false;
        try {
            registry.typePermit("b", 6, windows);
        } catch (IllegalStateException expected) {
            rejected = true;
        }
        assertTrue("Σ(cap) 超过 lane 窗口必须失败", rejected);
    }

    /**
     * 配置里声明了 {@code <Type>} 但没有对应类型 → 启动期失败。
     * <p>
     * 显式传入「配置声明了哪些类型」而不是读单例：发布的默认配置里不写 {@code <Type>}
     * （它必须对应已登记类型，否则消费方一启动就失败），所以这条失败路径只能靠传入集合来验证。
     */
    @Test
    public void typeWithoutEntryFailsFast() {
        TypeRegistry registry = new TypeRegistry();
        boolean rejected = false;
        String message = null;
        try {
            registry.requireConfiguredTypesRegistered(Set.of("actor_test_capped"));
        } catch (IllegalStateException expected) {
            rejected = true;
            message = expected.getMessage();
        }
        assertTrue("未匹配的 <Type> 必须启动期失败", rejected);
        assertTrue("报错必须列出未匹配的类型：" + message, message != null && message.contains("actor_test_capped"));
    }

    private static final class ScopeCountingEntry extends ActorTypeEntry {
        private static final String TYPE = "scope-count-test";
        private final AtomicInteger scopeCalls = new AtomicInteger();

        private ScopeCountingEntry() {
            super(TYPE, ActorLane.NORMAL);
        }

        @Override
        protected ActorScope scopeOf(ActorKey actorKey) {
            scopeCalls.incrementAndGet();
            return UNIT_7;
        }
    }

    private static final class ScopeCloseEntry extends ActorTypeEntry {
        private static final String TYPE = "scope-close-test";

        private ScopeCloseEntry() {
            super(TYPE, ActorLane.NORMAL);
        }

        @Override
        protected ActorScope scopeOf(ActorKey actorKey) {
            return UNIT_7;
        }
    }

    /** 超时用例专用类型：挂在自己的 scope 上，避免与 UNIT_7 的计数互相干扰。 */
    private static final class TimeoutScopeEntry extends ActorTypeEntry {

        private static final String TYPE = "scope-timeout-test";

        private static final ActorScope SCOPE = new ActorScope("unit", 99);

        private TimeoutScopeEntry() {
            super(TYPE, ActorLane.NORMAL);
        }

        @Override
        protected ActorScope scopeOf(ActorKey actorKey) {
            return SCOPE;
        }
    }

    private static final class NoCapEntry extends ActorTypeEntry {
        private static final String TYPE = "scope-nocap-test";

        private NoCapEntry() {
            super(TYPE, ActorLane.NORMAL);
        }
    }

    private static final class EntryA {
    }

    private static final class EntryB {
    }
}
