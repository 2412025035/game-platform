package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorRuntimeConfigTestAccess;

import com.zyd.game.actor.pool.ActorEntryTestAccess;

import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorRuntimeConfig;
import com.zyd.game.actor.pool.ActorRuntimeProfile;
import com.zyd.game.actor.pool.ModuleActorEntry;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 并发窗口（maxConcurrentTasks）取值口径回归：
 * <p>
 * - 默认自动推导：配置为 0 或不填时，按 {@code availableProcessors × max(windowFactor, IO 下界)} 计算；
 * - 倍数可配：{@code Common.windowFactor} 必须 &gt;= 1（非法值在配置加载期直接失败）；
 * - IO 下界：倍数配得比 {@link ActorRuntimeDefaults#MIN_AUTO_WINDOW_FACTOR} 小时按 32 生效；
 * - 显式设定：配置 &gt; 0 时强制使用该值（不受核数、倍数与下界影响）。
 * <p>
 * 窗口语义是"可运行 mailbox 上限"：本包（线程池版）里一个正在运行的 mailbox 占住一个平台线程，
 * 所以推导值还会被 {@code Common.sharedWorkerPoolSize} 封顶（见 {@link ActorRuntimeFactory#capToWorkerPool}）。
 * 虚拟线程版没有这一步（阻塞让出 carrier，窗口不占平台线程）。
 */
public class ActorRuntimeWindowSizingTest {
    /**
     * 配置里当前生效的自动推导倍数（{@code Common.windowFactor}）。
     * <p>
     * <b>刻意不写成常量</b>：它是<b>可调参数</b>（12 核机器上取 86 就是"想要窗口 ≈1024"）。
     * 把它的当前取值固化进用例，会让每一次合法调参都变成失败 ——
     * 2026-09-29 实测：把 {@code windowFactor} 从 32 调到 86，本类立刻挂 3 条
     * （{@code shouldReadWindowFactorFromConfig} /
     * {@code shouldApplyAutoSizedWindowToRealRuntime} /
     * {@code shouldApplyAutoSizedWindowToSwornProfileRuntime}），
     * 而代码本身没有任何问题。
     * <p>
     * 用例该守的是<b>口径</b>（窗口 = 核数 × max(倍数, 下界)、显式值优先于一切、非法值快速失败），
     * 不是那个数字 —— 数字属于配置，改配置是运维动作，不该让测试变成它的看门人。
     */
    private static int configuredFactor() {
        return ActorRuntimeFactory.effectiveWindowFactor(
                ActorRuntimeConfig.getInstance().profileConfig(ActorRuntimeProfile.GLOBAL));
    }

    /**
     * 代码侧的自动推导下界（{@link ActorRuntimeDefaults#MIN_AUTO_WINDOW_FACTOR}）。
     */
    private static final int IO_FLOOR_FACTOR = ActorRuntimeDefaults.MIN_AUTO_WINDOW_FACTOR;

    /**
     * 未配置（哨兵 0）时按核数 × 倍数推导：8 核生产机应得到 256，而不是历史值 16。
     */
    @Test
    public void shouldDeriveWindowFromAvailableProcessorsWhenNotConfigured() {
        int factor = configuredFactor();
        int effective = Math.max(factor, IO_FLOOR_FACTOR);
        assertEquals(8 * effective, resolveAuto(0, 8));
        assertEquals(12 * effective, resolveAuto(0, 12));
        assertEquals(32 * effective, resolveAuto(0, 32));
    }

    /**
     * 倍数可配：<b>高于 IO 下界</b>时完全按配置值生效（下界只兜底、不封顶）。
     */
    @Test
    public void shouldHonorConfiguredWindowFactor() {
        assertEquals(8 * 64, resolveAuto(0, 8, 64));
        assertEquals(8 * 96, resolveAuto(0, 8, 96));
        assertEquals(12 * 128, resolveAuto(0, 12, 128));
    }

    /**
     * IO 下界：倍数小于下界时按 32 生效（IO 型业务不手配也能拿到足够窗口）。
     * <p>
     * 动机来自实测：8 核 × 2 = 16 个窗口时，10ms IO 下吞吐上限约 1335 msg/s；
     * 窗口 256 时可达 17391 msg/s，差 13 倍。
     */
    @Test
    public void shouldApplyIoFloorWhenConfiguredFactorIsSmaller() {
        assertTrue("下界必须显著大于按核数的朴素推导", IO_FLOOR_FACTOR > 2);
        // 用<b>显式小倍数</b>验证"被下界抬起"，不要用配置里当前的值：
        // 那个值可能本来就在下界之上（2026-09-29：配置从 32 调到 86 后，
        // 原本依赖"配置值 < 下界"的断言立刻不成立了 —— 而代码没有任何问题）。
        assertEquals(8 * IO_FLOOR_FACTOR, resolveAuto(0, 8, 1));
        assertEquals(8 * IO_FLOOR_FACTOR, resolveAuto(0, 8, 2));
        // 恰好等于下界时不触发补偿日志分支，但结果一致
        assertEquals(8 * IO_FLOOR_FACTOR, resolveAuto(0, 8, IO_FLOOR_FACTOR));
        // 高于下界时按配置值走，不被压回下界
        assertEquals(8 * (IO_FLOOR_FACTOR + 1), resolveAuto(0, 8, IO_FLOOR_FACTOR + 1));
    }

    /**
     * 非法/异常输入也必须产出可用窗口，不能退化成 0（0 会让 runtime 直接停摆）。
     * <p>
     * 核数为 0/负数按 1 处理；倍数非法按 1 处理 —— 之后仍受 IO 下界保护，因此结果都是 {@code 1 × 下界}。
     */
    @Test
    public void shouldAlwaysProduceUsableWindow() {
        assertEquals(IO_FLOOR_FACTOR, ActorRuntimeFactory.resolveMaxConcurrentTasks(0, 0, 1));
        assertEquals(IO_FLOOR_FACTOR, ActorRuntimeFactory.resolveMaxConcurrentTasks(0, -4, 2));
        assertEquals(IO_FLOOR_FACTOR, ActorRuntimeFactory.resolveMaxConcurrentTasks(-1, 1, 1));
        // 防御性下限：倍数 < 1 时按 1 处理后仍受 IO 下界保护
        assertEquals(8 * IO_FLOOR_FACTOR, ActorRuntimeFactory.resolveMaxConcurrentTasks(0, 8, 0));
        assertEquals(8 * IO_FLOOR_FACTOR, ActorRuntimeFactory.resolveMaxConcurrentTasks(0, 8, -3));
    }

    /**
     * 显式设定必须原样生效（自设定窗口），不受核数、倍数与 IO 下界影响。
     */
    @Test
    public void shouldHonorExplicitConfiguredWindow() {
        assertEquals(48, ActorRuntimeFactory.resolveMaxConcurrentTasks(48, 8, 2));
        assertEquals(512, ActorRuntimeFactory.resolveMaxConcurrentTasks(512, 12, 2));
        assertEquals(1, ActorRuntimeFactory.resolveMaxConcurrentTasks(1, 8, 9));
        // 显式 1 是最小窗口：即使小于 IO 下界推导值也必须保持 1（CPU 密集型档位靠这个压住）
        assertEquals(1, ActorRuntimeFactory.resolveMaxConcurrentTasks(1, 32, 1));
    }
    /**
     * 配置里必须能读到合法倍数，并且它真的参与推导。
     */
    @Test
    public void shouldReadWindowFactorFromConfig() {
        int factor = configuredFactor();
        assertTrue("XML 中 Common.windowFactor 必须 >= 1（< 1 会在配置加载期直接失败），实际=" + factor,
                factor >= 1);
        // 守"它真的参与推导"，而不是守它的具体取值 —— 见 configuredFactor() 的说明。
        int cores = Runtime.getRuntime().availableProcessors();
        assertEquals(cores * Math.max(factor, IO_FLOOR_FACTOR),
                resolveAuto(0, cores));
    }

    /**
     * 端到端：XML 默认应走"自动推导"，且 runtime 实际窗口等于推导值（含 IO 下界）。
     */
    @Test(timeout = 30_000L)
    public void shouldApplyAutoSizedWindowToRealRuntime() {
        int configured = ActorRuntimeConfig.getInstance()
                .profileConfig(ActorRuntimeProfile.GLOBAL)
                .maxConcurrentTasks();
        assertEquals("XML 默认应使用自动推导（maxConcurrentTasks 为 0 或不填）", 0, configured);

        ActorRuntime runtime = ActorRuntimeFactory.createRuntime(ActorRuntimeProfile.GLOBAL);
        try {
            int expected = capToWorkerPool(resolveAutoForProfile(ActorRuntimeProfile.GLOBAL, configured,
                    Runtime.getRuntime().availableProcessors()));
            assertEquals("runtime 实际窗口必须等于按核数推导（再按工作池封顶）的值",
                    expected, ActorRuntimeTestSupport.maxConcurrentTasksOf(runtime));
            int cores = Runtime.getRuntime().availableProcessors();
            assertTrue("自动推导的窗口必须足以承载 IO 型并发（受工作池大小约束），实际=" + expected
                            + ", 池=" + ActorControlPlane.mailboxPoolSize(),
                    expected >= Math.min(cores * IO_FLOOR_FACTOR, ActorControlPlane.mailboxPoolSize()));
        } finally {
            ActorRuntimeTestSupport.shutdownQuietly(runtime);
        }
    }

    /**
     * 端到端：Sworn 档位同样默认自动推导，且按需创建时窗口正确。
     */
    @Test(timeout = 30_000L)
    public void shouldApplyAutoSizedWindowToSwornProfileRuntime() throws Exception {
        int configured = ActorRuntimeConfig.getInstance()
                .profileConfig(ActorRuntimeProfile.SWORN)
                .maxConcurrentTasks();
        assertEquals("XML 中 Sworn 档位默认应使用自动推导", 0, configured);

        // 注册一个绑定 SWORN 档位的模块并提交一次，触发 sworn runtime 按需创建。
        SwornWindowEntry entry = new SwornWindowEntry();
        assertEquals(3, ActorEntryTestAccess.invokeCritical(entry, SwornWindowEntry.key(1L), () -> 3)
                .get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
                .intValue());

        ActorRuntime swornRuntime = ActorRuntimeTestSupport.runtimesOf(ActorManager.INSTANCE)
                .get(ActorRuntimeProfile.SWORN);
        assertEquals("sworn runtime 实际窗口必须等于按核数推导（再按工作池封顶）的值（用该档位自己的倍数与下界）",
                capToWorkerPool(resolveAutoForProfile(ActorRuntimeProfile.SWORN, configured,
                        Runtime.getRuntime().availableProcessors())),
                ActorRuntimeTestSupport.maxConcurrentTasksOf(swornRuntime));
    }

    /**
     * 非法倍数必须快速失败：倍数 < 1 会推导出 0 窗口，runtime 直接停摆。
     */
    @Test
    public void shouldRejectInvalidWindowFactor() {
        expectIllegalState(() -> ActorRuntimeConfigTestAccess.validateWindowFactor(0), "windowFactor=0 必须被拒绝");
        expectIllegalState(() -> ActorRuntimeConfigTestAccess.validateWindowFactor(-1), "windowFactor 负数必须被拒绝");
        ActorRuntimeConfigTestAccess.validateWindowFactor(1);
        ActorRuntimeConfigTestAccess.validateWindowFactor(configuredFactor());
    }

    /**
     * 非法逐档位下界必须快速失败：下界 &lt; 1 会让"核数 × 下界"退化。
     */
    @Test
    public void shouldRejectInvalidMinWindowFactor() {
        expectIllegalState(() -> ActorRuntimeConfigTestAccess.validateMinWindowFactor(0),
                "minWindowFactor=0 必须被拒绝（0 是继承哨兵，不能显式写在直接调用里）");
        expectIllegalState(() -> ActorRuntimeConfigTestAccess.validateMinWindowFactor(-5),
                "minWindowFactor 负数必须被拒绝");
        ActorRuntimeConfigTestAccess.validateMinWindowFactor(1);
        ActorRuntimeConfigTestAccess.validateMinWindowFactor(IO_FLOOR_FACTOR);
    }

    /**
     * 逐档位覆盖的继承语义：档位不填（0）时分别继承 {@code Common.windowFactor} 与代码默认下界。
     */
    @Test
    public void shouldInheritWindowParametersWhenProfileDoesNotOverride() {
        ActorRuntimeConfig config = ActorRuntimeConfig.getInstance();
        for (ActorRuntimeProfile profile : ActorRuntimeProfile.values()) {
            ActorRuntimeConfig.RuntimeProfileConfig profileConfig = config.profileConfig(profile);
            assertEquals("档位不填时应继承 Common.windowFactor，profile=" + profile,
                    config.windowFactor(), ActorRuntimeFactory.effectiveWindowFactor(profileConfig));
            assertEquals("档位不填时应继承代码默认下界，profile=" + profile,
                    IO_FLOOR_FACTOR, ActorRuntimeFactory.effectiveMinWindowFactor(profileConfig));
        }
    }

    /**
     * 逐档位覆盖的生效语义：{@code >0} 时用档位自己的值，不再继承 —— 包括<b>下界也要一起改</b>才能压低窗口。
     * <p>
     * 端到端验证（真读 XML 的 override 路径）见文档 §20.4：用 {@code actor-window-tune.ps1 setfactor}
     * 临时给某档位写一份倍数，探针实测该档位窗口变化、另一档位不受影响。
     */
    @Test
    public void shouldUsePerProfileOverrideWhenConfigured() {
        // 纯函数口径：档位倍数覆盖后按覆盖值推导，与 Common 无关
        assertEquals("Global 覆盖为 8 时窗口 = 核数 × 8",
                8 * 8, resolveAutoWithOverride(0, 8, 8, 1));
        assertEquals("Global 覆盖为 8、下界仍为 32 时被下界抬起",
                8 * IO_FLOOR_FACTOR, resolveAutoWithOverride(0, 8, 8, IO_FLOOR_FACTOR));
        assertEquals("同时把下界也设为 1 才能拿到 核数 × 1",
                8, resolveAutoWithOverride(0, 8, 1, 1));
        assertEquals("下界高于倍数时取倍数侧不变（max 语义）",
                12 * 48, resolveAutoWithOverride(0, 12, 48, 16));
        assertEquals("显式 maxConcurrentTasks 仍然优先于一切覆盖",
                77, resolveAutoWithOverride(77, 12, 999, 999));
    }

    /**
     * 逐档位覆盖的组合口径（纯函数）：覆盖值参与 {@code max(倍数, 下界)}，显式窗口仍优先于一切。
     */
    private static int resolveAutoWithOverride(int configured, int cores, int factorOverride, int floorOverride) {
        return ActorRuntimeFactory.resolveMaxConcurrentTasks(configured, cores, factorOverride, floorOverride);
    }

    /**
     * 用配置中<b>当前生效</b>的倍数额解析窗口，等价于工厂内部调用方式（含代码默认 IO 下界）。
     */
    private static int resolveAuto(int configured, int availableProcessors) {
        return resolveAuto(configured, availableProcessors, configuredFactor());
    }

    /**
     * 按指定档位配置里生效的倍数与下界解析窗口。
     * <p>
     * 两个 runtime 用例必须走它而不是 {@code resolveAuto}：档位可以有自己的
     * {@code windowFactor}/{@code minWindowFactor} 覆盖，用 Common 的值算该档位的期望值是错的
     * （而且这种错在"档位恰好没覆盖"时不会暴露 —— 典型的假通过）。
     */
    private static int resolveAutoForProfile(ActorRuntimeProfile profile,
                                            int configured, int availableProcessors) {
        ActorRuntimeConfig.RuntimeProfileConfig profileConfig =
                ActorRuntimeConfig.getInstance().profileConfig(profile);
        return ActorRuntimeFactory.resolveMaxConcurrentTasks(
                configured, availableProcessors,
                ActorRuntimeFactory.effectiveWindowFactor(profileConfig),
                ActorRuntimeFactory.effectiveMinWindowFactor(profileConfig));
    }

    /**
     * 线程池版：推导值还要被共享工作池大小封顶，与
     * {@link ActorRuntimeFactory#resolveWindow} 的口径一致。
     * <p>
     * 期望值必须走同一条封顶逻辑，否则在"池大小小于推导值"的机器上用例会假红
     * （代码没问题，是期望值算错了）。
     */
    private static int capToWorkerPool(int requested) {
        return ActorRuntimeFactory.capToWorkerPool(requested, ActorControlPlane.mailboxPoolSize());
    }

    private static int resolveAuto(int configured, int availableProcessors, int factor) {
        return ActorRuntimeFactory.resolveMaxConcurrentTasks(
                configured, availableProcessors, factor, IO_FLOOR_FACTOR);
    }

    private static void expectIllegalState(Runnable action, String message) {
        try {
            action.run();
            fail(message);
        } catch (IllegalStateException expected) {
            // 预期路径
        }
    }

    /**
     * 绑定 SWORN 档位的测试入口。
     */
    private static final class SwornWindowEntry extends ModuleActorEntry {
        private SwornWindowEntry() {
            super("windowtest-sworn", ActorRuntimeProfile.SWORN, 4);
        }

        private static ActorKey key(long teamId) {
            return ActorKey.of("windowtest-sworn", "team", teamId);
        }
    }
}
