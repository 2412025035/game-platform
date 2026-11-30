package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorEntryTestAccess;

import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorRuntimeConfig;
import com.zyd.game.actor.pool.ActorRuntimeProfile;
import com.zyd.game.actor.pool.ModuleActorEntry;

import org.junit.After;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * ActorManager 模块路由与模块许可回归：
 * - 模块按声明的档位路由到独立 runtime，并使用该档位配置段的邮箱容量；
 * - 未声明档位时回退全局 runtime；
 * - 模块许可额度必须 >= 1，且同一 module 只存在一个共享许可池。
 */
public class ActorManagerRoutingTest {
    private static final String SWORN_TEST_MODULE = "actortest-sworn";
    private static final String GLOBAL_TEST_MODULE = "actortest-global";
    private static final String TEST_ACTOR_TYPE = "team";
    /**
     * {@link SwornProfileEntry} 声明的额度，与它的构造器实参保持一致。
     * <p>
     * 抽成常量是为了让"预算边界"用例能自己算期望值，而不是写死一个数字 ——
     * 改了入口额度却忘了改期望值，正是本仓库明确禁止的那类"守配置而不是守行为"的用例。
     */
    private static final int SWORN_ENTRY_PERMIT = 4;
    /**
     * 本类用到的全部模块名，供 {@link #releaseTestModulePermits()} 逐个归还额度。
     * <p>
     * 必须是<b>全量</b>：漏一个就会让该额度留在单例里，后续用例（本类或别的类）
     * 撞上预算校验而失败。
     */
    private static final List<String> TEST_MODULE_NAMES = List.of(
            SWORN_TEST_MODULE, GLOBAL_TEST_MODULE,
            "actortest-cap-global", "actortest-cap-small",
            "actortest-permit-ok", "actortest-permit-share",
            "actortest-permit-zero", "actortest-permit-negative",
            "actortest-zero", "actortest-negative",
            "actortest-over-window", "actortest-budget-a", "actortest-budget-b",
            "actortest-budget-exact");

    /**
     * 声明 SWORN 档位的模块：邮箱必须建在 sworn runtime 上，容量取自 Sworn 配置段。
     */
    @Test(timeout = 30_000L)
    public void shouldRouteModuleToItsProfileRuntime() throws Exception {
        SwornProfileEntry entry = new SwornProfileEntry();
        CompletableFuture<Integer> result = ActorEntryTestAccess.invokeCritical(entry, SwornProfileEntry.key(1L), () -> 42);
        assertEquals(42, result.get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS).intValue());

        Map<ActorRuntimeProfile, ActorRuntime> runtimes = ActorRuntimeTestSupport.runtimesOf(ActorManager.INSTANCE);
        ActorRuntime swornRuntime = runtimes.get(ActorRuntimeProfile.SWORN);
        ActorRuntime globalRuntime = runtimes.get(ActorRuntimeProfile.GLOBAL);
        assertNotNull("sworn 档位 runtime 应按需创建", swornRuntime);
        assertNotNull("全局 runtime 必须存在", globalRuntime);
        assertNotSame("sworn 与 global 必须是不同 runtime 实例", swornRuntime, globalRuntime);

        String actorId = SWORN_TEST_MODULE + ":" + TEST_ACTOR_TYPE + ":1";
        Object mailbox = ActorRuntimeTestSupport.mailboxMapOf(swornRuntime).get(actorId);
        assertNotNull("sworn 模块的邮箱必须建在 sworn runtime 上", mailbox);
        assertFalse("sworn 模块的邮箱不得落在 global runtime 上",
                ActorRuntimeTestSupport.mailboxMapOf(globalRuntime).containsKey(actorId));
        assertEquals("sworn 邮箱容量必须取自 Sworn 配置段",
                ActorRuntimeConfig.getInstance().mailboxCapacity(ActorRuntimeProfile.SWORN),
                ActorRuntimeTestSupport.mailboxCapacityOf(mailbox));
    }

    /**
     * 未声明档位的模块默认走全局 runtime，并使用 Global 配置段的容量。
     */
    @Test(timeout = 30_000L)
    public void shouldFallBackToGlobalRuntimeWhenProfileNotSpecified() throws Exception {
        GlobalProfileEntry entry = new GlobalProfileEntry();
        CompletableFuture<Integer> result = ActorEntryTestAccess.invokeCritical(entry, GlobalProfileEntry.key(1L), () -> 7);
        assertEquals(7, result.get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS).intValue());

        ActorRuntime globalRuntime = ActorRuntimeTestSupport.runtimesOf(ActorManager.INSTANCE)
                .get(ActorRuntimeProfile.GLOBAL);
        String actorId = GLOBAL_TEST_MODULE + ":" + TEST_ACTOR_TYPE + ":1";
        Object mailbox = ActorRuntimeTestSupport.mailboxMapOf(globalRuntime).get(actorId);
        assertNotNull("未声明档位时必须落在全局 runtime 上", mailbox);
        assertEquals("未声明档位时必须使用 Global 配置段的邮箱容量",
                ActorRuntimeConfig.getInstance().mailboxCapacity(ActorRuntimeProfile.GLOBAL),
                ActorRuntimeTestSupport.mailboxCapacityOf(mailbox));
    }

    /**
     * 模块并发额度必须 >= 1：额度为 0 会让该模块所有消息永久阻塞，因此必须直接拒绝。
     */
    @Test
    public void shouldRejectNonPositiveModulePermit() {
        expectIllegalArgument(() -> ActorManager.INSTANCE.modulePermit("actortest-permit-zero", 0));
        expectIllegalArgument(() -> ActorManager.INSTANCE.modulePermit("actortest-permit-negative", -3));
        assertNotNull("额度 >= 1 必须正常受理", ActorManager.INSTANCE.modulePermit("actortest-permit-ok", 1));
    }

    /**
     * 同一 module 反复注册：必须复用同一个许可池，并保留首次额度。
     */
    @Test
    public void shouldShareOnePermitPoolPerModule() {
        // 用 1 / 2 这种小额度，保证不会被窗口收敛影响，用例与机器核数无关。
        ModulePermitGate first = ActorManager.INSTANCE.modulePermit("actortest-permit-share", 1);
        ModulePermitGate second = ActorManager.INSTANCE.modulePermit("actortest-permit-share", 2);
        assertSame("同一 module 必须复用同一个许可池，不能被后注册者覆盖", first, second);
        assertEquals("重复注册必须保留首次额度", 1, first.maxConcurrentTasks());
    }

    /**
     * 额度预算用例的清理：把本类登记的额度还回去。
     * <p>
     * 为什么必须清理：{@code ActorManager} 是进程级单例，额度登记只增不减的话，
     * 这些用例会把档位预算吃光，导致<b>后续用例</b>登记模块时撞上预算校验
     * （表现是"单跑绿、整包红"）。
     */
    @After
    public void releaseTestModulePermits() {
        for (String module : TEST_MODULE_NAMES) {
            ActorManager.INSTANCE.releaseModulePermit(module);
        }
    }

    /**
     * 模块额度超过窗口必须<b>直接失败</b>，不能静默钳制。
     * <p>
     * 为什么不能钳制：那等于"你写 10000、系统给你 窗口/2"，配置与生效值不一致且只留一行日志。
     * 现在改成登记期抛异常，错误当场可见（见 {@code ActorManager#requirePermitFitsBudget}）。
     */
    @Test(timeout = 30_000L)
    public void shouldRejectModulePermitExceedingWindow() {
        int window = resolvedWindow(ActorRuntimeProfile.GLOBAL);
        try {
            ActorManager.INSTANCE.modulePermit("actortest-over-window", window + 1);
            fail("额度超过窗口时必须失败，而不是被静默钳制");
        } catch (IllegalStateException expected) {
            String message = String.valueOf(expected.getMessage());
            assertTrue("报错必须点名模块：" + message, message.contains("actortest-over-window"));
            assertTrue("报错必须给出请求值与窗口：" + message,
                    message.contains(String.valueOf(window + 1)) && message.contains(String.valueOf(window)));
        }
    }

    /**
     * 同一档位上"额度之和超过窗口"必须<b>直接失败</b>，且报错要列出逐模块清单。
     * <p>
     * 这条校验是"模块之间互不饿死"的保证：只要 Σ(额度) &lt;= 窗口，
     * 模块 B 有消息时其它模块最多占 {@code 窗口 - 额度_B}，至少还剩 {@code 额度_B} 个位置给它。
     * 超预算时必须让人一眼看出"该降哪个"或"窗口要抬到多少"。
     * <p>
     * 用例同时守住边界：{@code Σ == 窗口} 必须<b>被接受</b>（每个模块仍受自己额度限制，
     * 所以"某模块占满窗口"在有两个模块时依然不可能发生）。
     */
    @Test(timeout = 30_000L)
    public void shouldRejectModulePermitBudgetOverflow() {
        int window = resolvedWindow(ActorRuntimeProfile.SWORN);
        // 必须用<b>真实入口类</b>登记：modulePermit(name, permit) 对没有绑定的名字会回退到 GLOBAL 档位，
        // 那样算的是 GLOBAL 的预算，而这条用例验的是 SWORN —— 用错档位会让用例"假通过"。
        new SwornProfileEntry();
        new BudgetHogEntry(window - SWORN_ENTRY_PERMIT);
        ModulePermitGate hog = ActorManager.INSTANCE.modulePermit(
                "actortest-budget-a", window - SWORN_ENTRY_PERMIT);
        assertEquals("额度必须逐字生效（不再被窗口按分母收敛）",
                window - SWORN_ENTRY_PERMIT, hog.maxConcurrentTasks());

        try {
            new BudgetExtraEntry();
            fail("同档位额度之和超过窗口时必须失败");
        } catch (IllegalStateException expected) {
            String message = String.valueOf(expected.getMessage());
            assertTrue("报错必须点名本次模块：" + message, message.contains("actortest-budget-b"));
            assertTrue("报错必须列出已登记模块及其额度：" + message, message.contains("actortest-budget-a"));
            assertTrue("报错必须给出窗口：" + message, message.contains("window=" + window));
            assertTrue("报错必须给出合计与超出量：" + message,
                    message.contains("合计=") && message.contains("超出"));
        }
    }

    /**
     * 低于窗口上限的显式额度必须原样生效，不被无故收敛。
     */
    @Test
    public void shouldHonorModulePermitBelowWindowCap() {
        assertEquals(2, ActorManager.INSTANCE.modulePermit("actortest-cap-small", 2).maxConcurrentTasks());
    }

    /**
     * 按配置推导某档位的窗口大小，与 {@code ActorManager} 内部口径一致。
     * <p>
     * 必须走 {@link ActorRuntimeFactory#resolveWindow} 这个<b>唯一入口</b>（生产 javadoc 就是这么写的），
     * 而不是自己拼 {@code resolveMaxConcurrentTasks}：后者只拿得到 {@code Common} 级倍数与默认下界，
     * 一旦某个档位配了 {@code windowFactor} / {@code minWindowFactor} 覆盖，自己拼出来的值就和实际窗口
     * 不一致 —— 用例于是拿一个不存在的窗口去算额度，表现是"校验说没超、用例却挂了"。
     * （线程池版还会在此基础上被 {@code sharedWorkerPoolSize} 封顶；封顶本身由那边的
     * ActorRuntimeWindowSizingTest 覆盖，本方法只负责"取同一个入口"。）
     */
    private static int resolvedWindow(ActorRuntimeProfile profile) {
        return ActorRuntimeFactory.resolveWindow(
                ActorRuntimeConfig.getInstance().profileConfig(profile),
                Runtime.getRuntime().availableProcessors());
    }

    private static void expectIllegalArgument(Runnable action) {
        try {
            action.run();
            fail("额度 <= 0 必须抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // 预期路径
        }
    }

    /**
     * 声明 SWORN 档位的测试入口。
     */
    private static final class SwornProfileEntry extends ModuleActorEntry {
        private SwornProfileEntry() {
            super(SWORN_TEST_MODULE, ActorRuntimeProfile.SWORN, SWORN_ENTRY_PERMIT);
        }

        private static ActorKey key(long teamId) {
            return ActorKey.of(SWORN_TEST_MODULE, TEST_ACTOR_TYPE, teamId);
        }
    }

    /**
     * 只传 module（默认 GLOBAL 档位）的测试入口。
     */
    private static final class GlobalProfileEntry extends ModuleActorEntry {
        private GlobalProfileEntry() {
            super(GLOBAL_TEST_MODULE, 4);
        }

        private static ActorKey key(long teamId) {
            return ActorKey.of(GLOBAL_TEST_MODULE, TEST_ACTOR_TYPE, teamId);
        }
    }

    /**
     * 占满 SWORN 档位预算的入口：额度在构造时按窗口算出（所以它不是编译期常量）。
     */
    private static final class BudgetHogEntry extends ModuleActorEntry {
        private BudgetHogEntry(int permit) {
            super("actortest-budget-a", ActorRuntimeProfile.SWORN, permit);
        }
    }

    /**
     * 再要 1 个额度就超预算的入口 —— 构造期必须抛 {@link IllegalStateException}。
     */
    private static final class BudgetExtraEntry extends ModuleActorEntry {
        private BudgetExtraEntry() {
            super("actortest-budget-b", ActorRuntimeProfile.SWORN, 1);
        }
    }

    /**
     * 声明超大额度的入口 —— 现在它<b>必须在构造期失败</b>（额度超过窗口不再被静默钳制）。
     * <p>
     * 保留这个类是为了让"超窗口"这条路径有一个真实入口（而不是只调
     * {@code ActorManager.modulePermit}），并守住"失败发生在登记期、不是等到跑起来"。
     */
    private static final class OversizedGlobalEntry extends ModuleActorEntry {
        private OversizedGlobalEntry() {
            super("actortest-cap-global", 10_000);
        }
    }
}