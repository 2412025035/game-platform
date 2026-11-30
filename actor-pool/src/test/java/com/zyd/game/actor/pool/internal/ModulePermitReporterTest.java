package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorMailboxConfig;
import com.zyd.game.actor.pool.ActorMessageLevel;
import com.zyd.game.actor.pool.ActorRuntimeMonitor;
import com.zyd.game.actor.pool.ActorRuntimeProfile;
import com.zyd.game.actor.pool.ActorShutdownDisposition;
import com.zyd.game.actor.pool.ActorTask;
import com.zyd.game.actor.pool.ModuleActorEntry;
import com.zyd.game.actor.pool.ModulePermitStats;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 模块额度观测面的回归（{@link ModulePermitReporter} 与 {@link ModulePermitStats#deniedAcquires()}）。
 * <p>
 * 存在的理由：{@code actor_runtime.xml} 的 {@code <Module>} 是"按模块分配资源"的唯一手段，
 * 但要给某个模块定多少额度，必须有运行数据。在这之前：
 * <ul>
 *   <li>{@link ActorRuntimeMonitor#modulePermitSnapshot()} 已经实现，但<b>生产代码里零调用</b> ——
 *       观测出口只存在于压测工程，线上拿不到数据；</li>
 *   <li>{@code inFlight} 快照分不清"这个模块只是忙"和"它被额度限制住了"，
 *       而 {@code <Module>} 定错的后果是吞吐被静默限制住（不报错）。</li>
 * </ul>
 * 所以这里守两件事：<b>被额度挡回去的次数真的被数出来</b>（精确信号），
 * 以及<b>上报文本的判据与措辞</b>（人照着它去改配置）。
 */
public class ModulePermitReporterTest {

    /** 测试模块名。用独立前缀，避免和别的用例登记的模块串味。 */
    private static final String DENIED_MODULE = "permitreport";
    private static final String TYPE = "task";

    private ActorRuntime runtime;

    /**
     * 本套件<b>要求观测面开启</b>：峰值与拒绝计数都只在 {@link ActorObservation#ENABLED} 时维护，
     * 而观测面<b>生产默认关闭</b>，所以跑本套件必须带 {@code -Dcom.zyd.game.actor.pool.observe=true}
     * （{@code junit-misc-actor.txt} 里已带）。
     * <p>
     * 为什么显式失败而不是让用例自行退化：关掉之后 {@code peakInFlight()} 与
     * {@code modulePermitDenied(...)} 恒为 0，于是
     * <ul>
     *   <li>"断言 &gt; 0"的用例会失败（看得出来是参数问题）；</li>
     *   <li>"断言 == 0"的用例会<b>假通过</b> —— 例如"上报后峰值必须归零"，
     *       0 == 0 永远成立，接线断了也绿。</li>
     * </ul>
     * 后者更危险，所以这里用一个统一的前置断言把两种情况都变成"一眼能看懂的失败"。
     */
    @Before
    public void requireObservationEnabled() {
        assertTrue("本套件需要观测面开启：请加 -Dcom.zyd.game.actor.pool.observe=true"
                        + "（观测面生产默认关闭，见 ActorObservation 类注释）",
                ActorObservation.ENABLED);
    }

    @After
    public void tearDown() {
        ActorRuntimeTestSupport.shutdownQuietly(runtime);
        runtime = null;
    }

    /**
     * <b>被模块额度挡回去时必须被计数</b> —— 这是"额度不够"的唯一精确证据。
     * <p>
     * 构造：额度 = 1，同时投 4 个慢消息。第一个拿到额度，其余三个必然 {@code tryAcquire} 失败、
     * 退让 1ms 后回队。所以计数必然 &gt; 0。
     * <p>
     * 敏感性：把 {@code ActorRuntime} 里失败分支的 {@code recordModulePermitDenied(...)} 去掉，
     * 这条用例立刻失败（计数恒为 0）—— 这正是它存在的意义：
     * 没有计数时，上报里那一列永远是 0，看的人会误判成"额度从不紧张"。
     */
    @Test(timeout = 60_000L)
    public void deniedAcquiresCountsMailboxesBlockedByModulePermit() throws Exception {
        runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 4, 256, 64);
        ModulePermitGate singlePermit = new ModulePermitGate(1);
        runtime.setMailboxConfigResolver(actorId -> new ActorMailboxConfig(null, 64, singlePermit, null));

        CountDownLatch done = new CountDownLatch(4);
        for (int i = 0; i < 4; i++) {
            runtime.submit(ActorKey.of(DENIED_MODULE, TYPE, i).encode(), (ActorTask) () -> {
                ActorRuntimeTestSupport.sleepMillisUninterruptibly(60L);
                done.countDown();
            });
        }
        assertTrue("所有消息都应最终执行完（被挡回去只是回队，不是丢弃）", done.await(20, TimeUnit.SECONDS));

        long denied = runtime.modulePermitDenied(DENIED_MODULE);
        assertTrue("额度=1 而同时投了 4 条，必然出现'拿不到额度'；实测计数=" + denied, denied > 0L);
        assertEquals("没被挡过的模块应报 0（不能把别的模块的计数算进来）",
                0L, runtime.modulePermitDenied("permitreport-never-used"));
    }

    /**
     * 额度充裕时不该出现拒绝计数 —— 否则"denied &gt; 0"就不能作为"额度不够"的判据。
     */
    @Test(timeout = 60_000L)
    public void generousPermitProducesNoDenials() throws Exception {
        runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 4, 256, 64);
        ModulePermitGate generousPermit = new ModulePermitGate(64);
        runtime.setMailboxConfigResolver(actorId -> new ActorMailboxConfig(null, 64, generousPermit, null));

        CountDownLatch done = new CountDownLatch(4);
        for (int i = 0; i < 4; i++) {
            runtime.submit(ActorKey.of(DENIED_MODULE, TYPE, i).encode(), (ActorTask) done::countDown);
        }
        assertTrue(done.await(20, TimeUnit.SECONDS));
        assertEquals("额度 64 对 4 条消息绰绰有余，不该出现任何拒绝",
                0L, runtime.modulePermitDenied(DENIED_MODULE));
    }

    /**
     * <b>端到端接线</b>：真实跑过消息之后，闸门必须记下区间峰值，且 {@code peakAndReset} 能读后清零。
     * <p>
     * 这条守的是"{@code ActorMailbox.tryAcquireModulePermit()} → {@code ModulePermitGate.tryAcquire()}
     * 里确实更新了峰值"这段接线。只测 {@code ModulePermitReporter.lines(...)}（纯函数）测不到它 ——
     * 而它恰好是最容易漏的地方：闸门类型从裸 {@code Semaphore} 换过来时，若忘了在
     * {@code tryAcquire} 里更新，上报会永远显示 {@code peak=0}，
     * 读的人会据此得出"这个模块不需要额度"的<b>反结论</b>。
     * <p>
     * 敏感性：删掉 {@code ModulePermitGate.tryAcquire()} 里的
     * {@code peakInFlight.accumulateAndGet(...)} 一行，本用例立刻失败。
     */
    @Test(timeout = 60_000L)
    public void gateRecordsPeakInFlightAcrossRealMailboxExecution() throws Exception {
        runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 4, 256, 64);
        ModulePermitGate gate = new ModulePermitGate(4);
        runtime.setMailboxConfigResolver(actorId -> new ActorMailboxConfig(null, 64, gate, null));

        CountDownLatch done = new CountDownLatch(3);
        for (int i = 0; i < 3; i++) {
            runtime.submit(ActorKey.of(DENIED_MODULE, TYPE, i).encode(), (ActorTask) () -> {
                ActorRuntimeTestSupport.sleepMillisUninterruptibly(80L);
                done.countDown();
            });
        }
        assertTrue(done.await(20, TimeUnit.SECONDS));

        int peak = gate.peakInFlight();
        assertTrue("3 条消息真跑过之后，闸门必须记下峰值 >= 1；实测=" + peak, peak >= 1);
        assertTrue("峰值不得越过额度（不变量）: peak=" + peak + ", permit=" + gate.maxConcurrentTasks(),
                peak <= gate.maxConcurrentTasks());
        int cleared = gate.peakAndReset();
        assertEquals("peakAndReset 必须返回清零前的峰值（读+清是一次原子操作）", peak, cleared);
        assertEquals("清零后再次读取必须为 0（区间语义）", 0, gate.peakInFlight());
    }

    /**
     * 上报文本：{@code denied} 增量 &gt; 0 时必须给出"额度不够"的明确判断与可照做的建议。
     * <p>
     * 断言措辞而不只是断言数字，是因为这份输出是给人改配置用的：
     * 只写一个数字，看的人不知道该往哪边调。
     */
    @Test
    public void reportLineFlagsInsufficientPermitWhenDeniedDeltaIsPositive() {
        ModulePermitStats stat = new ModulePermitStats(
                "sworn_team", ActorRuntimeProfile.SWORN, 64, "override(<Module>)", 64, 64, 100, 900L);
        // 上次基线 100 → 本周期增量 800
        List<String> lines = ModulePermitReporter.lines(List.of(stat), Map.of("sworn_team", 100L), 60_000L);

        assertEquals(1, lines.size());
        String line = lines.get(0);
        assertTrue("要带上模块名与生效额度: " + line, line.contains("module=sworn_team") && line.contains("permit=64"));
        assertTrue("要带上本周期增量（不是累计值）: " + line, line.contains("denied=800"));
        assertTrue("必须给出'额度不够'的结论: " + line, line.contains("额度不够"));
        assertTrue("要给出可照做的建议（加大哪个模块）: " + line, line.contains("<Module name=\"sworn_team\""));
    }

    /**
     * 第一次上报（没有基线）时，把累计值当作增量 —— 不能显示成 0，
     * 否则"启动后一直在被挡"的模块在第一行里看起来完全正常。
     */
    @Test
    public void firstReportUsesCumulativeValueAsDelta() {
        ModulePermitStats stat = new ModulePermitStats(
                "sworn_user", ActorRuntimeProfile.SWORN, 128, "default(Common)", 3, 5, 2, 42L);
        List<String> lines = ModulePermitReporter.lines(List.of(stat), Map.of(), 60_000L);
        assertTrue("第一次上报要把累计值当增量显示: " + lines.get(0), lines.get(0).contains("denied=42"));
    }

    /**
     * 没有拒绝但采样占用贴顶时<b>不能</b>直接下"额度不够"的结论 ——
     * 也可能是下游（DB/RPC）到顶，此时加额度只会让排队更长。
     */
    @Test
    public void highUsageWithoutDenialsDoesNotClaimInsufficientPermit() {
        ModulePermitStats stat = new ModulePermitStats(
                "sworn_user", ActorRuntimeProfile.SWORN, 128, "default(Common)", 128, 128, 100, 7L);
        List<String> lines = ModulePermitReporter.lines(List.of(stat), Map.of("sworn_user", 7L), 60_000L);
        String line = lines.get(0);
        assertTrue("本周期无拒绝: " + line, line.contains("denied=0"));
        assertFalse("无拒绝时不得断言额度不够: " + line, line.contains("额度不够"));
        assertTrue("要提醒先确认是否到平台期: " + line, line.contains("平台期"));
    }

    /**
     * 空闲模块（<b>本周期一次额度获取都没观察到</b>，峰值 = 0）：必须显式报"数据不足"。
     * <p>
     * 这条用例过去断言的是"不该出现任何判断"（一行干净的数字），而线上实测证明那是个坑：
     * 2026-09-29 主服 + 跨服连续 <b>157 个周期</b>、3 个模块全部 {@code peak=0, denied=0}，
     * 那 157 行没有任何注解 —— 读的人看到一列干净的数字，第一反应是"额度配大了、可以调小"，
     * 而真实原因是<b>流量根本没进 Actor</b>（远端共享跨服占着建队入口，`Can't find method` 59 条）。
     * "没流量"与"很闲"在报告里必须长得不一样，所以现在要求把结论说出来。
     * <p>
     * 与 {@link #lowConcurrencyWithTrafficAdvisesShrinkingPermit()} 成对：两者都是低占用，
     * 唯一区别是"到底跑过没有"（峰值 0 与 1），而结论必须相反 ——
     * 这条守的就是那个区分。
     */
    @Test
    public void idleModuleReportsInsufficientDataInsteadOfHeadroom() {
        ModulePermitStats stat = new ModulePermitStats(
                "sworn_global", ActorRuntimeProfile.SWORN, 128, "default(Common)", 0, 0, 0, 5L);
        List<String> lines = ModulePermitReporter.lines(List.of(stat), Map.of("sworn_global", 5L), 60_000L);
        String line = lines.get(0);
        assertTrue(line.contains("denied=0"));
        assertTrue("峰值 0 必须显式说明是'数据不足'，不能沉默: " + line, line.contains("数据不足"));
        assertFalse("peak=0 不支持'额度不够': " + line, line.contains("额度不够"));
        assertFalse("peak=0 时占用必然为 0，不该出现'贴顶待确认': " + line, line.contains("平台期"));
        assertFalse("peak=0 绝不能报'额度有富余'—— 那会让人去调小一个从未压过的模块: " + line,
                line.contains("富余"));
    }

    /**
     * 报告必须带上额度的<b>来源</b>：{@code permit=128} 是"特意配的"还是"还没配过"，含义相反，
     * 而只报数字时两者长得一样。
     * <p>
     * 实测场景：生产 XML 里一个 {@code <Module>} 都没有，三个模块全是 {@code default(Common)} = 128
     * —— 这恰恰是"该按模块调了"的信号，但报告里只有 {@code permit=128}，
     * 看不出这个模块是"调过"还是"没调过"。
     */
    @Test
    public void reportLineCarriesPermitSource() {
        ModulePermitStats overridden = new ModulePermitStats(
                "sworn_user", ActorRuntimeProfile.SWORN, 96, "override(<Module>)", 40, 48, 42, 0L);
        ModulePermitStats fallback = new ModulePermitStats(
                "sworn_global", ActorRuntimeProfile.SWORN, 128, "default(Common)", 40, 48, 31, 0L);

        String overriddenLine = ModulePermitReporter.lines(List.of(overridden), Map.of(), 60_000L).get(0);
        String fallbackLine = ModulePermitReporter.lines(List.of(fallback), Map.of(), 60_000L).get(0);

        assertTrue("要能看出是特意配的: " + overriddenLine,
                overriddenLine.contains("source=override(<Module>)"));
        assertTrue("要能看出是跟着默认值走: " + fallbackLine,
                fallbackLine.contains("source=default(Common)"));
        assertTrue("summary() 也要带上它，日志与上报才一致: " + overridden.summary(),
                overridden.summary().contains("source=override(<Module>)"));
    }

    /**
     * 有流量但从不并发（峰值 = 1，额度 128）→ 这是"额度配大了"的证据，必须给出调小的建议。
     * <p>
     * 与 {@link #idleModuleProducesPlainLine()} 成对：两者都是低占用，
     * 唯一区别是"到底跑过没有"（峰值 0 与 1），而结论必须相反 ——
     * 这条守的就是那个区分。
     */
    @Test
    public void lowConcurrencyWithTrafficAdvisesShrinkingPermit() {
        ModulePermitStats stat = new ModulePermitStats(
                "sworn_user", ActorRuntimeProfile.SWORN, 128, "default(Common)", 0, 1, 0, 5L);
        List<String> lines = ModulePermitReporter.lines(List.of(stat), Map.of("sworn_user", 5L), 60_000L);
        String line = lines.get(0);
        assertTrue("要报出区间峰值: " + line, line.contains("peak=1"));
        assertFalse("没有拒绝就不能说'额度不够': " + line, line.contains("额度不够"));
        assertTrue("峰值远低于额度 → 必须给出可调小的判断: " + line, line.contains("富余"));
    }

    /**
     * <b>配置了但没有任何模块登记的 {@code <Module>} 必须被找出来</b>。
     * <p>
     * 这条覆盖的是"配了没生效"：模块名写错时额度会<b>静默</b>回退到
     * {@code Common.moduleMaxConcurrentTasks}，过去只有对着启动日志逐条比对才能发现。
     */
    @Test
    public void unmatchedConfiguredModulesAreDetected() {
        List<String> unmatched = ModulePermitReporter.unmatchedConfiguredModules(
                Set.of("sworn_team", "sworn_user", "sworn_teams"),
                Set.of("sworn_team", "sworn_user", "sworn_global"));
        assertEquals("只应报出没登记的那个（sworn_teams 是 sworn_team 的错拼）",
                List.of("sworn_teams"), unmatched);

        assertTrue("全部匹配时不该有告警",
                ModulePermitReporter.unmatchedConfiguredModules(
                        Set.of("a"), Set.of("a")).isEmpty());
        assertTrue("没有配置任何 <Module> 时也不该有告警",
                ModulePermitReporter.unmatchedConfiguredModules(Set.of(), Set.of("a")).isEmpty());
        assertTrue("一个模块都没登记时，所有配置项都算未匹配",
                ModulePermitReporter.unmatchedConfiguredModules(Set.of("a", "b"), Set.of()).size() == 2);
    }

    /**
     * 周期解析：空白/非法值回退默认；0 与负数表示关闭（由调用方判定）。
     */
    @Test
    public void intervalParsingFallsBackToDefault() {
        assertEquals(ModulePermitReporter.DEFAULT_INTERVAL_MILLIS,
                ModulePermitReporter.resolveIntervalMillis((String) null));
        assertEquals(ModulePermitReporter.DEFAULT_INTERVAL_MILLIS,
                ModulePermitReporter.resolveIntervalMillis("  "));
        assertEquals(ModulePermitReporter.DEFAULT_INTERVAL_MILLIS,
                ModulePermitReporter.resolveIntervalMillis("abc"));
        assertEquals(5_000L, ModulePermitReporter.resolveIntervalMillis("5000"));
        assertEquals(0L, ModulePermitReporter.resolveIntervalMillis("0"));
        assertEquals(-1L, ModulePermitReporter.resolveIntervalMillis("-1"));
    }

    /**
     * 观测面总开关：属性名与<b>取值解析</b>。
     * <p>
     * 断言默认<b>关闭</b>（生产语义）：这套观测是为定 {@code <Module>} 临时要的数据，
     * 不是服务运行的必要条件；默认开启会让每台生产机都为它付代价。
     * 属性名也要守住 —— 生产文档、压测命令行、以及"怎么开"的说明都引用它，
     * 改名而不同步文档会让"我明明按文档开了"变成一场空排查。
     * <p>
     * 用纯函数 {@code resolveEnabled} 而不是读 {@code ENABLED} 来断言默认值：
     * {@code ENABLED} 是本 JVM 的类初始化结果，而本套件<b>必须</b>带
     * {@code -Dcom.zyd.game.actor.pool.observe=true} 才能跑（见 {@link #requireObservationEnabled()}），
     * 所以在这个 JVM 里它恒为 true，断言不了"未设置时是关的"。
     */
    @Test
    public void observationSwitchHasDocumentedNameAndIsOffByDefault() {
        assertEquals("属性名被文档与命令行引用，改名必须同步", "com.zyd.game.actor.pool.observe",
                ActorObservation.ENABLED_PROPERTY);
        assertFalse("未设置时必须关闭（生产默认）", ActorObservation.resolveEnabled((String) null));
        assertFalse("空串按未设置处理", ActorObservation.resolveEnabled(""));
        assertFalse("空白按未设置处理", ActorObservation.resolveEnabled("   "));
        assertTrue("显式 true 才开启", ActorObservation.resolveEnabled("true"));
        assertTrue("忽略大小写", ActorObservation.resolveEnabled("TRUE"));
        assertTrue("允许首尾空白", ActorObservation.resolveEnabled(" true "));
        assertFalse("'false' 当然关闭", ActorObservation.resolveEnabled("false"));
        // 白名单而不是黑名单：写 0 / 1 的人显然想表达"关/开"，但只有 true 才开 ——
        // 与 modulePermitReportMillis=0 表示关闭的习惯保持一致，避免"0 被当成开启"。
        assertFalse("只认 true：'0' 不算开启", ActorObservation.resolveEnabled("0"));
        assertFalse("只认 true：'1' 不算开启", ActorObservation.resolveEnabled("1"));
        assertFalse("只认 true：'yes' 不算开启", ActorObservation.resolveEnabled("yes"));
    }

    /**
     * 关闭态必须<b>自己声明</b>：提示里要写出属性名，以及"放 JVM 选项、不是程序实参"。
     * <p>
     * 存在的理由（2026-09-22 实测踩到）：把 {@code -Dcom.zyd.game.actor.pool.observe=true} 写进 IDEA 的
     * <b>【程序实参】</b>（那是 {@code main} 的 {@code args}，不是 JVM 系统属性）后，
     * 进程照常启动、不报任何错，而 {@code System.getProperty} 返回 {@code null}
     * → 观测<b>静默关闭</b>，人以为已经开了。
     * 原先关闭态一行都不打，于是"日志里没有上报行"同时对应"没开观测"与"开了但没流量"，
     * 而这两种原因的处置完全相反。
     * <p>
     * 敏感性：把提示里的 "JVM options" / "(NOT the program arguments)" 删掉，
     * 这条用例立刻失败 —— 那正是让人重新踩回同一个坑的改法。
     */
    @Test
    public void disabledNoticeStatesPropertyNameAndWhereToPutIt() {
        String notice = ModulePermitReporter.disabledNotice();
        assertTrue("必须写出属性名（否则看的人不知道改哪个开关）: " + notice,
                notice.contains(ActorObservation.ENABLED_PROPERTY));
        assertTrue("必须说清放在 JVM 选项里: " + notice, notice.contains("JVM options"));
        assertTrue("必须显式排除程序实参（实测就是踩在这上面）: " + notice,
                notice.contains("NOT the program arguments"));
        assertTrue("必须点明'没这行 ≠ 额度没问题': " + notice,
                notice.contains("not 'permit is fine'"));
    }

    /**
     * 端到端：经 {@link ActorManager#modulePermitStats()} 也能读到拒绝计数
     * （{@code ModulePermitStats.deniedAcquires} 是上报唯一的取值来源）。
     * <p>
     * 这条用一个真实登记的模块入口跑一遍，确保"runtime 计数 → ActorManager 聚合"
     * 这一段没接错（接错的表现是上报里永远是 0，而单测 runtime 那一层却过）。
     */
    @Test(timeout = 60_000L)
    public void modulePermitStatsSurfacesDeniedAcquires() throws Exception {
        ReportedEntry entry = new ReportedEntry();
        try {
            ActorManager.INSTANCE.modulePermit(REPORTED_MODULE, 1);
            for (int i = 0; i < 4; i++) {
                ActorManager.INSTANCE.submit(ActorKey.of(REPORTED_MODULE, TYPE, i).encode(),
                        (Runnable) () -> ActorRuntimeTestSupport.sleepMillisUninterruptibly(60L),
                        ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
            }
            assertTrue("等待出现额度拒绝计数",
                    waitUntil(() -> deniedOf(REPORTED_MODULE) > 0L, 10L));
            ModulePermitStats stat = ActorRuntimeMonitor.modulePermitSnapshot(REPORTED_MODULE);
            assertTrue("快照里应能读到该模块", stat != null);
            assertTrue("deniedAcquires 必须透出到快照（上报唯一的取值来源），实测="
                    + stat.deniedAcquires(), stat.deniedAcquires() > 0L);
            // 峰值也必须透出：它是"额度该配多大"的依据，只把 denied 接出来是不够的
            // （denied 只能证明"不够"，证明不了"配大了"）。这一段接错的表现是
            // 上报里 peak 恒为 0，读的人会得出"这个模块不需要额度"的反结论。
            assertTrue("peakInFlight 必须透出到快照，实测=" + stat.peakInFlight(),
                    stat.peakInFlight() >= 1);
            assertTrue("summary() 也要带上它，日志与上报才一致: " + stat.summary(),
                    stat.summary().contains("denied="));
        } finally {
            entry.shutdownModule();
            ActorManager.INSTANCE.discardModuleMailboxes(REPORTED_MODULE);
        }
    }

    /** 上报用例专用的模块名（独立于其它用例，避免互相污染）。 */
    private static final String REPORTED_MODULE = "permitreport-reported";

    /**
     * <b>端到端</b>：登记一个额度=1 的模块、把它压到出现额度拒绝，然后走一次上报，
     * 断言输出的行里确实带着"额度不够"的判断。
     * <p>
     * 这条覆盖的是"采集 → 聚合 → 算增量 → 措辞"整条链路（前面几条只测了其中的纯函数）。
     * 漏掉它的话，最典型的故障是"runtime 里数对了，但 {@code ActorManager} 聚合时没带上"——
     * 表现是上报里 {@code denied} 永远是 0，看的人会误判成"额度从不紧张"。
     */
    @Test(timeout = 60_000L)
    public void reportOnceSurfacesInsufficientPermitForRealModule() throws Exception {
        ReportedEntry entry = new ReportedEntry();
        try {
            ActorManager.INSTANCE.modulePermit(REPORTED_MODULE, 1);
            for (int i = 0; i < 4; i++) {
                ActorManager.INSTANCE.submit(ActorKey.of(REPORTED_MODULE, TYPE, i).encode(),
                        (Runnable) () -> ActorRuntimeTestSupport.sleepMillisUninterruptibly(60L),
                        ActorMessageLevel.CRITICAL, ActorShutdownDisposition.MUST_CONSUME);
            }
            assertTrue("等待出现额度拒绝计数", waitUntil(() -> deniedOf(REPORTED_MODULE) > 0L, 10L));

            List<String> lines = ModulePermitReporter.reportOnce(60_000L);
            String reported = null;
            for (String line : lines) {
                if (line.contains("module=" + REPORTED_MODULE)) {
                    reported = line;
                    break;
                }
            }
            assertTrue("上报里必须包含这个已登记的模块；实际输出=" + lines, reported != null);
            assertTrue("额度=1 且被压出过拒绝 → 必须给出'额度不够'的判断: " + reported,
                    reported.contains("额度不够"));
            assertTrue("建议里要指明是哪个模块: " + reported,
                    reported.contains("<Module name=\"" + REPORTED_MODULE + "\""));
            // 上报必须顺带把峰值清零（区间语义）。不清的话下一次上报会把两个区间的峰值混起来，
            // 表现是"某个周期明明空闲却报出很高的 peak"，读的人会误判成"额度一直很紧"。
            ModulePermitStats after = ActorRuntimeMonitor.modulePermitSnapshot(REPORTED_MODULE);
            assertTrue("上报后必须还能读到这个模块", after != null);
            assertEquals("上报后峰值必须归零（区间语义）", 0, after.peakInFlight());
        } finally {
            entry.shutdownModule();
            ActorManager.INSTANCE.discardModuleMailboxes(REPORTED_MODULE);
        }
    }

    private static long deniedOf(String module) {
        ModulePermitStats stat = ActorRuntimeMonitor.modulePermitSnapshot(module);
        return stat == null ? 0L : stat.deniedAcquires();
    }

    /**
     * 轮询等待条件成立（与同包其它用例的写法一致）。
     */
    private static boolean waitUntil(java.util.function.BooleanSupplier condition, long timeoutSeconds) {
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(10L);
        }
        return condition.getAsBoolean();
    }

    /**
     * 一个只用于登记额度的模块入口（不创建 actor、不需要业务 actor 工厂）。
     */
    private static final class ReportedEntry extends ModuleActorEntry {
        private ReportedEntry() {
            super(REPORTED_MODULE, ActorRuntimeProfile.GLOBAL, 1);
        }
    }
}
