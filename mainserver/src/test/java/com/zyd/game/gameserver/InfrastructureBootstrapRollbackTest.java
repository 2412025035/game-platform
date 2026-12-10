package com.zyd.game.gameserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/**
 * {@link InfrastructureBootstrap} 的<b>资源账本与逆序回收</b>守卫（不需要外部依赖，默认构建里跑）。
 *
 * <h2>为什么这条必须单独测</h2>
 * 原来的 {@code init()} 是一条直线：任何一步抛异常就直接往上抛，<b>前面已经开的步骤没人收</b>。
 * 而两套引擎都不会替它收 —— 引擎只回滚「已经进入 initialized 列表的组件」，
 * 观察者是<b>在 init 里抛异常</b>的那一方，从来没成功返回，因此不在那个列表里
 * （2026-10-30 R00 复核；见 {@code platform-results/2026-10-30_R00/README.md}）。
 * 这条路径的真实后果是：第 2 段（配置链）失败时，第 1 段的连接池、第 3 段起的调度线程都留在进程里，
 * 而现象只是「启动失败」，看不出还有东西没关。
 *
 * <h2>为什么用替身步骤</h2>
 * 真的走 4 段要连 MySQL / Redis / RMI。这里要验证的是<b>账本语义</b>（记账时点、逆序、单步失败不阻断），
 * 与「基础设施本身能不能起来」是两件事 —— 后者由 {@code InfraStartupTest} 与端到端探针覆盖。
 *
 * <h2>它证明什么、不证明什么</h2>
 * 证明：① 失败时按逆序回收<b>已开</b>步骤（包括抛异常那一步自己，因为它可能做了一半）；
 * ② 成功后的 destroy 也走同一条逆序路径；③ 未初始化就 destroy 不碰任何单例；
 * ④ 某一步回收失败不会拦住其余步骤。
 * <b>不证明</b>：4 个真实步骤的 stop 都幂等 —— 那是读实现核对的结论（见类注释的账本口径），
 * 不是用例能替代的。
 */
public class InfrastructureBootstrapRollbackTest {

    @Test
    public void startFailureRollsBackOpenedStepsInReverseOrder() {
        List<String> events = new ArrayList<String>();
        InfrastructureBootstrap bootstrap = new InfrastructureBootstrap(Arrays.asList(
                new RecordingStep("a", events, false, false),
                new RecordingStep("b", events, false, false),
                new RecordingStep("c", events, true, false)), false);

        int failedBefore = InfrastructureBootstrap.failedInitCount();
        try {
            bootstrap.init();
            fail("第 3 段抛异常时 init 必须向上抛，不能降级成「半可用」");
        } catch (RuntimeException expected) {
            assertTrue("必须原样抛出那一步的异常（不改类型、不包一层看不出原因的东西）",
                    expected.getMessage().contains("第 c 段失败"));
        }

        assertEquals("先记账再执行 → 抛异常那一步也要回收，然后严格逆序", Arrays.asList(
                "start a", "start b", "start c", "stop c", "stop b", "stop a"), events);
        assertEquals("失败次数必须记上", failedBefore + 1, InfrastructureBootstrap.failedInitCount());
    }

    @Test
    public void successfulInitThenDestroyStopsInReverseOrder() {
        List<String> events = new ArrayList<String>();
        InfrastructureBootstrap bootstrap = new InfrastructureBootstrap(Arrays.asList(
                new RecordingStep("a", events, false, false),
                new RecordingStep("b", events, false, false)), false);

        int initBefore = InfrastructureBootstrap.completedInitCount();
        int destroyBefore = InfrastructureBootstrap.completedDestroyCount();

        bootstrap.init();
        bootstrap.destroy();

        assertEquals("成功后 destroy 走同一条逆序路径", Arrays.asList(
                "start a", "start b", "stop b", "stop a"), events);
        assertEquals("成功 init 必须计数（探针用它判断观察者有没有被装配）",
                initBefore + 1, InfrastructureBootstrap.completedInitCount());
        assertEquals("destroy 完成必须计数（探针用它判断关闭路径有没有走到）",
                destroyBefore + 1, InfrastructureBootstrap.completedDestroyCount());
    }

    @Test
    public void destroyWithoutInitTouchesNothing() {
        List<String> events = new ArrayList<String>();
        InfrastructureBootstrap bootstrap = new InfrastructureBootstrap(Arrays.asList(
                new RecordingStep("a", events, false, false)), false);

        bootstrap.destroy();

        assertTrue("未初始化就 destroy 时账本为空，不能去碰任何全局单例（它们可能根本没建起来）",
                events.isEmpty());
    }

    @Test
    public void stopFailureDoesNotBlockRemainingSteps() {
        List<String> events = new ArrayList<String>();
        InfrastructureBootstrap bootstrap = new InfrastructureBootstrap(Arrays.asList(
                new RecordingStep("a", events, false, false),
                new RecordingStep("b", events, false, false),
                new RecordingStep("c", events, false, true)), false);

        bootstrap.init();
        bootstrap.destroy();

        assertEquals("某一步回收失败不能拦住其余步骤（否则连接池/RMI 永远不释放）", Arrays.asList(
                "start a", "start b", "start c", "stop c", "stop b", "stop a"), events);
    }

    @Test
    public void destroyIsIdempotentAfterRollback() {
        List<String> events = new ArrayList<String>();
        InfrastructureBootstrap bootstrap = new InfrastructureBootstrap(Arrays.asList(
                new RecordingStep("a", events, false, false),
                new RecordingStep("b", events, true, false)), false);

        try {
            bootstrap.init();
            fail("第 2 段抛异常时 init 必须失败");
        } catch (RuntimeException expected) {
            // 期望
        }
        events.clear();

        bootstrap.destroy();
        assertTrue("init 已经自行回滚过，引擎若再调一次 destroy 不能重复销毁", events.isEmpty());
    }

    /** 记录 start/stop 的步骤替身；可以配置成在 start 或 stop 时抛异常。 */
    private static final class RecordingStep implements InfrastructureBootstrap.Step {

        private final String name;
        private final List<String> events;
        private final boolean failOnStart;
        private final boolean failOnStop;

        private RecordingStep(String name, List<String> events, boolean failOnStart, boolean failOnStop) {
            this.name = name;
            this.events = events;
            this.failOnStart = failOnStart;
            this.failOnStop = failOnStop;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public void start() {
            events.add("start " + name);
            if (failOnStart) {
                throw new RuntimeException("第 " + name + " 段失败（替身）");
            }
        }

        @Override
        public void stop() {
            events.add("stop " + name);
            if (failOnStop) {
                throw new RuntimeException("第 " + name + " 段回收失败（替身）");
            }
        }
    }
}
