package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorEntryTestAccess;
import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorLane;
import com.zyd.game.actor.pool.ActorRuntimeConfig;
import com.zyd.game.actor.pool.ActorRuntimeConfigTestAccess;
import com.zyd.game.actor.pool.ActorTypeEntry;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * lane 窗口取值口径：显式 window 或核数 × windowFactor 求出请求值，
 * 再按 {@code Common.sharedWorkerPoolSize} 封顶。不存在隐藏的 32 倍下界。
 */
public class ActorRuntimeWindowSizingTest {

    private static int configuredFactor() {
        return ActorRuntimeFactory.effectiveWindowFactor(
                ActorRuntimeConfig.getInstance().laneConfig(ActorLane.NORMAL));
    }

    @Test
    public void shouldDeriveWindowFromAvailableProcessorsAndConfiguredFactor() {
        int factor = configuredFactor();
        assertEquals(8 * factor, resolveAuto(0, 8));
        assertEquals(12 * factor, resolveAuto(0, 12));
        assertEquals(32 * factor, resolveAuto(0, 32));
    }

    @Test
    public void shouldHonorConfiguredWindowFactorWithoutHiddenFloor() {
        assertEquals(8, resolveAuto(0, 8, 1));
        assertEquals(16, resolveAuto(0, 8, 2));
        assertEquals(8 * 64, resolveAuto(0, 8, 64));
        assertEquals(12 * 128, resolveAuto(0, 12, 128));
    }

    @Test
    public void shouldAlwaysProduceUsableWindow() {
        assertEquals(1, ActorRuntimeFactory.resolveMaxConcurrentTasks(0, 0, 1));
        assertEquals(2, ActorRuntimeFactory.resolveMaxConcurrentTasks(0, -4, 2));
        assertEquals(1, ActorRuntimeFactory.resolveMaxConcurrentTasks(-1, 1, 1));
        assertEquals(8, ActorRuntimeFactory.resolveMaxConcurrentTasks(0, 8, 0));
        assertEquals(8, ActorRuntimeFactory.resolveMaxConcurrentTasks(0, 8, -3));
    }

    @Test
    public void shouldHonorExplicitConfiguredWindow() {
        assertEquals(48, ActorRuntimeFactory.resolveMaxConcurrentTasks(48, 8, 2));
        assertEquals(512, ActorRuntimeFactory.resolveMaxConcurrentTasks(512, 12, 2));
        assertEquals(1, ActorRuntimeFactory.resolveMaxConcurrentTasks(1, 8, 9));
    }

    @Test
    public void shouldReadWindowFactorFromConfig() {
        int factor = configuredFactor();
        assertTrue("XML 的 windowFactor 必须 >= 1，实际=" + factor, factor >= 1);
        int cores = Runtime.getRuntime().availableProcessors();
        assertEquals(cores * factor, resolveAuto(0, cores));
    }

    @Test(timeout = 30_000L)
    public void shouldApplyAutoSizedWindowToRealRuntime() {
        int configured = ActorRuntimeConfig.getInstance()
                .laneConfig(ActorLane.NORMAL)
                .explicitWindow();
        assertEquals("NORMAL 应使用 windowFactor 自动推导", 0, configured);

        ActorRuntime runtime = ActorRuntimeFactory.createRuntime(ActorLane.NORMAL);
        try {
            int expected = capToWorkerPool(ActorRuntimeFactory.resolveMaxConcurrentTasks(
                    configured, Runtime.getRuntime().availableProcessors(), configuredFactor()));
            assertEquals("runtime 实际窗口必须等于推导值再按工作池封顶",
                    expected, ActorRuntimeTestSupport.maxConcurrentTasksOf(runtime));
        } finally {
            ActorRuntimeTestSupport.shutdownQuietly(runtime);
        }
    }

    @Test(timeout = 30_000L)
    public void shouldApplyExplicitWindowToCriticalLaneRuntime() throws Exception {
        int configured = ActorRuntimeConfig.getInstance()
                .laneConfig(ActorLane.CRITICAL)
                .explicitWindow();
        assertEquals("CRITICAL 必须是显式窗口", 64, configured);

        CriticalWindowEntry entry = new CriticalWindowEntry();
        assertEquals(3, ActorEntryTestAccess.invoke(entry, CriticalWindowEntry.key(1L), () -> 3)
                .get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
                .intValue());

        ActorRuntime criticalRuntime = ActorRuntimeTestSupport.runtimesOf(ActorManager.INSTANCE)
                .get(ActorLane.CRITICAL);
        assertEquals(capToWorkerPool(configured),
                ActorRuntimeTestSupport.maxConcurrentTasksOf(criticalRuntime));
    }

    @Test
    public void shouldRejectInvalidWindowFactor() {
        expectIllegalState(() -> ActorRuntimeConfigTestAccess.validateWindowFactor(0), "windowFactor=0 必须被拒绝");
        expectIllegalState(() -> ActorRuntimeConfigTestAccess.validateWindowFactor(-1), "windowFactor 负数必须被拒绝");
        ActorRuntimeConfigTestAccess.validateWindowFactor(1);
        ActorRuntimeConfigTestAccess.validateWindowFactor(configuredFactor());
    }

    @Test
    public void everyLaneMustDeclareOneWindowSource() {
        ActorRuntimeConfig config = ActorRuntimeConfig.getInstance();
        for (ActorLane lane : ActorLane.registered()) {
            ActorRuntimeConfig.LaneConfig laneConfig = config.laneConfig(lane);
            assertTrue("每个 lane 必须声明窗口来源: " + lane,
                    laneConfig.explicitWindow() > 0 || laneConfig.windowFactor() > 0);
        }
    }

    private static int resolveAuto(int configured, int availableProcessors) {
        return resolveAuto(configured, availableProcessors, configuredFactor());
    }

    private static int resolveAuto(int configured, int availableProcessors, int factor) {
        return ActorRuntimeFactory.resolveMaxConcurrentTasks(configured, availableProcessors, factor);
    }

    private static int capToWorkerPool(int requested) {
        return ActorRuntimeFactory.capToWorkerPool(requested, ActorControlPlane.mailboxPoolSize());
    }

    private static void expectIllegalState(Runnable action, String message) {
        try {
            action.run();
            fail(message);
        } catch (IllegalStateException expected) {
            // 预期路径
        }
    }

    private static final class CriticalWindowEntry extends ActorTypeEntry {
        private CriticalWindowEntry() {
            super("windowtest-critical", ActorLane.CRITICAL, 4);
        }

        private static ActorKey key(long id) {
            return ActorKey.of("windowtest-critical", "team", id);
        }
    }
}
