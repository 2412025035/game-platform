package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorMailboxConfigResolver;
import com.zyd.game.actor.pool.ActorRuntimeProfile;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Phase 1 · 任务 1.4：{@link ModuleRegistry} 的登记/注销并发正确性与「卸载期间的档位预算归属」。
 * <p>
 * 这两条都只有 {<b>直接驱动 {@code ModuleRegistry}</b> 才测得到（{@code ActorManager} 是进程单例，
 * 用它会把测试绑定到全局状态与真实档位窗口上，反而测不准）。{@code ModuleRegistry} 与用例同包，
 * 所以可以直接 new 一个隔离实例。
 */
public class ActorModuleRegistryConcurrencyTest {

    /** mailbox 参数解析器：本用例不关心它，给默认值即可。 */
    private static final ActorMailboxConfigResolver RESOLVER = ActorMailboxConfigResolver.DEFAULT;

    /** 遗留邮箱守卫：本用例不涉及重新绑定，给空实现即可。 */
    private static final ModuleRegistry.OrphanGuard NO_ORPHANS = (module, profile) -> {
    };

    /**
     * 两个<b>不同入口类</b>并发登记同一 module：必须恰好一个成功、另一个抛 {@code IllegalStateException}。
     * <p>
     * 修复前 {@code registerModule} 没有持锁，「查是否存在 → 校验入口类 → 写绑定」是复合操作：
     * 两个线程可能双双通过 {@code existing == null}，于是双双写入 —— 后写者静默覆盖前者，
     * 「一个 module 只能有一个入口类」形同虚设。这里用若干轮「同时起步」把并发窗口放大。
     * <p>
     * 注：单轮在无锁实现下也可能恰好串行通过；多轮 + 同一起跑线是为了提高命中率，不是严格确定性
     * （真正的确定性判据在 {@link #unregisteringModuleKeepsItsProfileForBudgetAccounting()}）。
     */
    @Test(timeout = 60_000L)
    public void concurrentRegisterFromTwoEntryClassesLetsExactlyOneWin() throws Exception {
        String module = "actortest-registry-concurrent";
        int rounds = 100;
        AtomicInteger totalSuccesses = new AtomicInteger();

        for (int round = 0; round < rounds; round++) {
            ModuleRegistry registry = new ModuleRegistry();
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(2);
            AtomicInteger successes = new AtomicInteger();
            AtomicInteger illegalStateFailures = new AtomicInteger();

            Class<?> entryA = EntryA.class;
            Class<?> entryB = EntryB.class;
            Thread t1 = new Thread(() -> registerGuarded(
                    registry, module, entryA, start, done, successes, illegalStateFailures),
                    "registry-register-a-" + round);
            Thread t2 = new Thread(() -> registerGuarded(
                    registry, module, entryB, start, done, successes, illegalStateFailures),
                    "registry-register-b-" + round);
            t1.start();
            t2.start();
            start.countDown();
            assertTrue("两个登记线程应结束", done.await(10, TimeUnit.SECONDS));

            assertEquals("每轮必须恰好一个入口类登记成功（round=" + round + "）", 1, successes.get());
            assertEquals("另一个必须因入口类冲突而失败（round=" + round + "）", 1, illegalStateFailures.get());
            totalSuccesses.addAndGet(successes.get());
        }

        assertEquals("所有轮次合计应只有一半线程成功", rounds, totalSuccesses.get());
    }

    private static void registerGuarded(
            ModuleRegistry registry,
            String module,
            Class<?> entryType,
            CountDownLatch start,
            CountDownLatch done,
            AtomicInteger successes,
            AtomicInteger illegalStateFailures
    ) {
        try {
            start.await();
            registry.registerModule(module, ActorRuntimeProfile.GLOBAL, RESOLVER, entryType, NO_ORPHANS);
            successes.incrementAndGet();
        } catch (IllegalStateException expected) {
            illegalStateFailures.incrementAndGet();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            done.countDown();
        }
    }

    /**
     * <b>确定性</b>回归：模块注销后、许可尚未释放（模拟 {@code removeModuleMailboxes} 最长 15 秒的等待窗口），
     * 该模块的额度必须仍记在它<b>登记时的档位</b>上，不能被错算进 {@code GLOBAL}。
     * <p>
     * 修复前 {@code permitsOf} 靠反查 {@code moduleBindings} 推档位，绑定一被删就回退到 {@code GLOBAL}：
     * 于是正在卸载的 SWORN 模块（额度 90）会被算进 GLOBAL 预算，导致 GLOBAL 新登记一个 90 的模块时
     * 「合计 180 &gt; 窗口 100」而失败 —— 一次与 GLOBAL 完全无关的卸载，却让 GLOBAL 起不来。
     * <p>
     * 修复后许可条目自带登记档位，{@code permitsOf(GLOBAL)} 不会看到这个 SWORN 模块。
     */
    @Test(timeout = 30_000L)
    public void unregisteringModuleKeepsItsProfileForBudgetAccounting() {
        ModuleRegistry registry = new ModuleRegistry();
        // 两个档位窗口都给 100：额度 90 单独都放得下，90 + 90 放不下。
        ModuleRegistry.WindowResolver windows = profile -> 100;

        Class<?> swornEntry = EntryA.class;
        Class<?> globalEntry = EntryB.class;

        registry.registerModule("sworn-heavy", ActorRuntimeProfile.SWORN, RESOLVER, swornEntry, NO_ORPHANS);
        ModulePermitGate swornGate = registry.modulePermit("sworn-heavy", 90, windows);
        assertEquals(90, swornGate.maxConcurrentTasks());

        // 开始卸载：先摘绑定（许可仍在，模拟 removeModuleMailboxes 的等待窗口）。
        ActorRuntimeProfile owner = registry.unregisterModule("sworn-heavy", swornEntry);
        assertEquals("注销应返回登记时的档位", ActorRuntimeProfile.SWORN, owner);

        // 卸载窗口内，在 GLOBAL 登记一个 90 的模块：不得因那条 SWORN 额度被误算进 GLOBAL 而失败。
        registry.registerModule("global-mod", ActorRuntimeProfile.GLOBAL, RESOLVER, globalEntry, NO_ORPHANS);
        ModulePermitGate globalGate = registry.modulePermit("global-mod", 90, windows);
        assertNotNull(globalGate);
        assertEquals("GLOBAL 新模块的额度应逐字生效", 90, globalGate.maxConcurrentTasks());
    }

    /** 作为「入口类 A」的占位类型（{@code registerModule} 只比较 Class 身份）。 */
    private static final class EntryA {
    }

    /** 作为「入口类 B」的占位类型。 */
    private static final class EntryB {
    }
}
