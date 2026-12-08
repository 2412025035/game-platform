package com.zyd.game.actor.pool.internal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.zyd.game.actor.pool.ActorPermitExpansion;
import com.zyd.game.actor.pool.ActorPermitExpansionListener;
import com.zyd.game.actor.pool.ActorPermitExpansionPolicy;
import com.zyd.game.actor.pool.ActorRuntimeProfile;
import com.zyd.game.actor.pool.ModulePermitStats;

/**
 * <b>观测驱动扩容</b>：判据、上限、窗口夹取、以及"扩了要说出来"。
 *
 * <h2>这条链路上最容易被写错的四件事</h2>
 * <ol>
 *   <li><b>判据用错</b>：拿 {@code usage}（采样值）当"额度不够"，会把"只是忙"放大成扩容，
 *       于是额度一路涨到窗口分完 —— 而真正被额度限制住的模块反而分不到。所以判据只能是
 *       {@code denied} 的<b>区间增量</b>（累计值相减），本用例把两种情形都钉住；</li>
 *   <li><b>突破预算</b>：扩容改的是"该档位 Σ(额度)"，必须与登记互斥并在同一把锁内夹到窗口余量。
 *       夹不住的表现是"某天开始另一个模块被饿死"，而不是报错；</li>
 *   <li><b>没有上限</b>：自动扩容没有上限 = 把背压换成无界内存；</li>
 *   <li><b>静默扩容</b>：扩了但不留痕迹，事后无法解释"这个模块的额度怎么变成 96 了"。</li>
 * </ol>
 *
 * <h2>敏感性验证（1:1）</h2>
 * 把 {@code requirePermitFitsBudget} 式的窗口夹取删掉（直接用 {@code target}）→ 窗口夹取断言失败；
 * 把 {@code policy.nextPermit} 的上限判断改成 {@code target} 直接返回 → "到顶不再扩"失败；
 * 把 {@code delta} 改回累计值 {@code stat.deniedAcquires()}（不减去基线）→ "同一周期重复上报不会重复扩"失败。
 */
public class ModulePermitExpansionTest {

    private static final ModuleRegistry.WindowResolver WINDOW_1024 = profile -> 1024;

    @Test
    public void disabledPolicyNeverExpands() {
        ModuleRegistry registry = new ModuleRegistry();
        registry.modulePermit("quiet", 64, WINDOW_1024,
                () -> ActorPermitExpansionPolicy.none());

        assertNull("策略关闭时必须什么都不做（默认行为）",
                registry.tryExpandPermit("quiet", 100L, WINDOW_1024));
        assertEquals(64, registry.modulePermit("quiet", 64, WINDOW_1024).maxConcurrentTasks());
    }

    @Test
    public void deniedTrafficExpandsOneStepAndKeepsThePermitsUsable() {
        ModuleRegistry registry = new ModuleRegistry();
        ModulePermitGate gate = registry.modulePermit("busy", 64, WINDOW_1024,
                () -> ActorPermitExpansionPolicy.of(512));

        ActorPermitExpansion expansion = registry.tryExpandPermit("busy", 812L, WINDOW_1024);

        assertNotNull("有拒绝且有策略时必须扩容", expansion);
        assertEquals("busy", expansion.module());
        assertEquals(64, expansion.fromPermit());
        assertEquals(96, expansion.toPermit());
        assertEquals(812L, expansion.deniedInWindow());
        assertEquals(512, expansion.maxPermits());
        assertEquals("额度字段必须跟着变（报告读的是它）", 96, gate.maxConcurrentTasks());

        // 许可必须真的多出来：扩容不是只改个数字。原额度 64，这里能拿到 >64 次才算真的扩了。
        int acquired = 0;
        while (gate.tryAcquire()) {
            acquired++;
            if (acquired > 200) {
                break;
            }
        }
        assertEquals("扩容后可用的许可数必须等于新额度", 96, acquired);
    }

    @Test
    public void expansionIsClampedByTheWindowLeftForOtherModules() {
        ModuleRegistry registry = new ModuleRegistry();
        // 窗口 1000，先给邻居 400，本模块 400：本模块想 400->600 是允许的（600+400=1000）。
        registry.modulePermit("neighbour", 400, profile -> 1000, null);
        ModulePermitGate gate = registry.modulePermit("self", 400, profile -> 1000,
                () -> ActorPermitExpansionPolicy.of(1000));

        ActorPermitExpansion first = registry.tryExpandPermit("self", 5L, profile -> 1000);
        assertNotNull(first);
        assertEquals("600 + 邻居 400 = 窗口 1000，刚好放得下", 600, first.toPermit());

        assertNull("再扩一步需要 900，但窗口只剩 600：必须不扩，而不是突破预算",
                registry.tryExpandPermit("self", 5L, profile -> 1000));
        assertEquals("被夹住时额度不能变", 600, gate.maxConcurrentTasks());
    }

    @Test
    public void expansionStopsAtTheDeclaredCap() {
        ModuleRegistry registry = new ModuleRegistry();
        ModulePermitGate gate = registry.modulePermit("capped", 64, WINDOW_1024,
                () -> ActorPermitExpansionPolicy.of(100));

        ActorPermitExpansion first = registry.tryExpandPermit("capped", 1L, WINDOW_1024);
        assertEquals(96, first.toPermit());
        ActorPermitExpansion second = registry.tryExpandPermit("capped", 1L, WINDOW_1024);
        assertEquals("96 再 +48 会超 100，夹到 100", 100, second.toPermit());
        assertNull("到顶后不再产生事件（否则日志会一直说「扩了」）",
                registry.tryExpandPermit("capped", 1L, WINDOW_1024));
        assertEquals(100, gate.maxConcurrentTasks());
    }

    @Test
    public void unknownModuleIsIgnored() {
        ModuleRegistry registry = new ModuleRegistry();
        assertNull("没有登记过的模块不能被凭空扩容",
                registry.tryExpandPermit("nobody", 10L, WINDOW_1024));
    }

    /**
     * 上报内核：只有"本周期新增了拒绝"才扩；同一份累计值重复上报不能重复扩。
     */
    @Test
    public void onlyTheDeltaTriggersExpansion() {
        List<ModulePermitStats> stats = new ArrayList<>();
        stats.add(stat("busy", 0L));
        Map<String, Long> baseline = new HashMap<>();
        AtomicInteger calls = new AtomicInteger();
        Map<String, ActorPermitExpansion> expansions = new HashMap<>();

        // 第一次上报：denied 还是 0 → 不扩
        List<String> first = ModulePermitReporter.expandDeniedModules(stats, baseline, (module, delta) -> {
            calls.incrementAndGet();
            return null;
        });
        assertTrue(first.isEmpty());
        assertEquals("denied=0 时不该调扩容", 0, calls.get());

        // denied 累计涨到 25（本周期增量 25）→ 扩一次
        baseline.put("busy", 0L);
        stats.set(0, stat("busy", 25L));
        expansions.put("busy", new ActorPermitExpansion("busy", ActorRuntimeProfile.GLOBAL, 64, 96, 25L, 512));
        List<String> second = ModulePermitReporter.expandDeniedModules(stats, baseline,
                (module, delta) -> {
                    calls.incrementAndGet();
                    assertEquals("传给扩容器的必须是增量，不是累计值", 25L, delta.longValue());
                    return expansions.get(module);
                });
        assertEquals("扩了必须有一行", 1, second.size());
        assertTrue("这一行要能被 grep 出来：" + second.get(0), second.get(0).contains("EXPANDED"));
        assertTrue("还要带上判据（本周期拒绝次数）：" + second.get(0), second.get(0).contains("deniedInWindow=25"));
        assertEquals(1, calls.get());

        // 同一份累计值再来一轮（真实上报路径会在每轮末尾更新基线）→ 不扩
        baseline.put("busy", 25L);
        List<String> third = ModulePermitReporter.expandDeniedModules(stats, baseline,
                (module, delta) -> expansions.get(module));
        assertTrue("没有新增拒绝就不该再扩", third.isEmpty());
        assertEquals("扩容器不该被再调用一次", 1, calls.get());
    }

    /**
     * 监听器：扩了要通知，通知抛异常不能把上报打断。
     */
    @Test
    public void listenerSeesTheExpansionAndItsFailureDoesNotBreakReporting() {
        ActorPermitExpansion expansion =
                new ActorPermitExpansion("notify", ActorRuntimeProfile.SWORN, 64, 96, 7L, 256);
        AtomicReference<ActorPermitExpansion> seen = new AtomicReference<>();
        try {
            ModulePermitReporter.setExpansionListener(seen::set);
            List<String> lines = ModulePermitReporter.expandDeniedModules(
                    single(expansion), new HashMap<>(), (module, delta) -> expansion);
            assertEquals(1, lines.size());
            assertEquals("监听器必须收到同一个事件对象", expansion, seen.get());

            ModulePermitReporter.setExpansionListener(expansion1 -> {
                throw new IllegalStateException("boom");
            });
            List<String> afterThrow = ModulePermitReporter.expandDeniedModules(
                    single(expansion), new HashMap<>(), (module, delta) -> expansion);
            assertEquals("监听器抛异常时上报行仍要产出（否则观测跟着一起消失）", 1, afterThrow.size());
        } finally {
            ModulePermitReporter.setExpansionListener(null);
        }
    }

    private static List<ModulePermitStats> single(ActorPermitExpansion expansion) {
        List<ModulePermitStats> stats = new ArrayList<>();
        stats.add(stat(expansion.module(), expansion.deniedInWindow()));
        return stats;
    }

    private static ModulePermitStats stat(String module, long denied) {
        return new ModulePermitStats(module, ActorRuntimeProfile.GLOBAL, 64, "explicit(code)",
                0, 0, 0, denied);
    }
}
