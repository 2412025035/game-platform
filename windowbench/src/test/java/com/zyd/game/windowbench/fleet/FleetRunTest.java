package com.zyd.game.windowbench.fleet;

import com.zyd.game.windowbench.fleet.script.BuiltinScripts;
import org.junit.Test;

import java.time.Duration;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * "干净"判据的回归。
 * <p>
 * 这一组用例来自一次实测的假绿：脚本第一条请求（{@code 80_0}）被业务拒绝后玩家线程直接退出，
 * 10 个玩家 2.0 秒就跑完了配置 10 秒的轮次、峰值在线只有 4/10、每人只发出 1 条请求，
 * 而当时的判据只看超时/断连/协议错，于是这份什么都没测出来的报告被判成"干净 →
 * 这个玩家数承载得住"，还会进历史表。
 * <p>
 * 所以判据必须能区分两种"不干净"：
 * <ul>
 *   <li><b>容量类</b>（{@link FleetRun#capacityDegraded()}）：超时/断连/协议错/登录失败/掉队 ——
 *       对应"调窗口、调配置、加机器"；</li>
 *   <li><b>前提类</b>（{@link FleetRun#setupDegraded()}）：峰值在线不足、稳态时长没跑满、
 *       玩家中途退出 —— 加玩家永远不会改善它，要先对齐脚本与业务前提。</li>
 * </ul>
 * 两类混成一句"不干净"，调参就会调错方向。
 */
public class FleetRunTest {

    static {
        // 注册表在 fleet、脚本实现住在 fleet.script —— 装脚本这一步是显式的，
        // 用例在调 FleetConfig.load* / Scripts.* 之前必须先装（见 BuiltinScripts）。
        BuiltinScripts.install();
    }

    @Test
    public void fullRunIsClean() {
        FleetRun run = run(10, 10, 0, Duration.ofSeconds(10), Duration.ofSeconds(10), 0);
        assertTrue(run.degradationSummary(), run.isClean());
        assertFalse("干净的一轮不该被判成前提问题", run.setupDegraded());
        assertFalse("干净的一轮不该被判成容量问题", run.capacityDegraded());
    }

    /**
     * 提前收工（实测 2.0s / 配置 10s）不能算干净：稳态根本没跑起来，
     * 分位数与吞吐只覆盖了开头那一瞬。
     */
    @Test
    public void prematurelyEndedRunIsSetupDegraded() {
        FleetRun run = run(10, 10, 0, Duration.ofSeconds(10), Duration.ofSeconds(2), 0);
        assertFalse("只跑了配置时长的 20%，不能判干净", run.isClean());
        assertTrue("提前收工属于前提问题，不是容量问题", run.setupDegraded());
        assertFalse("没有超时/断连，不该记成容量问题", run.capacityDegraded());
        assertTrue("原因里要写出实际耗时与配置时长: " + run.degradationSummary(),
                run.degradationSummary().contains("实际耗时"));
    }

    /**
     * 峰值在线达不到配置的玩家数：这一轮没有把配置的玩家数跑起来，
     * 承载量只能按峰值算，所以不能判干净。
     */
    @Test
    public void peakBelowRequestedIsSetupDegraded() {
        FleetRun run = run(10, 4, 0, Duration.ofSeconds(10), Duration.ofSeconds(10), 0);
        assertFalse(run.isClean());
        assertTrue(run.setupDegraded());
        assertTrue("原因里要写出峰值在线: " + run.degradationSummary(),
                run.degradationSummary().contains("峰值在线 4/10"));
    }

    /**
     * 登录成功后中途退出的玩家（业务拒绝/脚本异常）：它们之后不再产生负载，
     * 所以这一轮不能用来谈承载量 —— 这正是那次假绿的直接成因。
     */
    @Test
    public void abortedPlayersMakeRunSetupDegraded() {
        FleetRun run = run(10, 10, 10, Duration.ofSeconds(10), Duration.ofSeconds(10), 0);
        assertFalse("有玩家中途退出就不能判干净", run.isClean());
        assertTrue(run.setupDegraded());
        assertTrue("原因里要写出中途退出的人数: " + run.degradationSummary(),
                run.degradationSummary().contains("中途退出 10 个玩家"));
    }

    /**
     * {@code iterationsPerPlayer > 0} 是"每玩家跑满固定轮数"的短促测试，
     * 本来就不按时长收工，不能因为"没跑满时长"被判成前提问题。
     */
    @Test
    public void iterationsModeDoesNotRequireFullDuration() {
        FleetRun run = run(10, 10, 0, Duration.ofSeconds(60), Duration.ofSeconds(1), 5);
        assertTrue(run.degradationSummary(), run.isClean());
    }

    /**
     * 时长卡在边界上（收工判定有调度误差）不能误判：留 5% 余量，
     * 配置 10s、实测 9.6s 仍算跑满。
     */
    @Test
    public void slightUndershootOfDurationIsTolerated() {
        FleetRun run = run(10, 10, 0, Duration.ofSeconds(10), Duration.ofMillis(9600), 0);
        assertTrue(run.degradationSummary(), run.isClean());
    }

    /**
     * 服务端真的承不住（超时）时仍要归到容量类，不能被"前提类"掩盖掉 ——
     * 否则排查方向会被带偏到脚本上去。
     */
    @Test
    public void serverSideTimeoutsStayCapacityRelated() {
        FleetConfig config = FleetConfig.loadDefault().withPlayers(10).withDuration(Duration.ofSeconds(10));
        FleetMetrics metrics = new FleetMetrics();
        metrics.failure(FleetMetrics.FailureKind.TIMEOUT);
        FleetRun run = new FleetRun(config, Scripts.byName("idle"), metrics, Duration.ofSeconds(10),
                Duration.ZERO, Duration.ofSeconds(10), FleetMetrics.Counters.zero(),
                10, 10, 10, 0, true);

        assertFalse(run.isClean());
        assertTrue("超时必须算容量问题", run.capacityDegraded());
        assertFalse("这一轮前提是好的，不该被标成前提问题", run.setupDegraded());
    }

    /**
     * 吞吐的分母必须是<b>稳态段</b>，不是整轮。
     * <p>
     * 这条守的是分段最容易错的地方：把两段的请求数加在一起、却只除以稳态窗口长度，
     * 会得到一个既不属于爬坡段也不属于稳态段的数 —— 而它看起来完全正常。
     * 实测依据：128 玩家档里爬坡段已经发掉了一部分请求（玩家上线就开始跑脚本），
     * 混算会让稳态吞吐虚高。
     */
    @Test
    public void throughputCountsOnlyTheSteadySegment() {
        FleetConfig config = FleetConfig.loadDefault()
                .withPlayers(10).withDuration(Duration.ofSeconds(10)).withRampUp(Duration.ofSeconds(5));
        FleetMetrics metrics = new FleetMetrics();
        for (int i = 0; i < 100; i++) {          // 爬坡段：100 条
            metrics.attempt(10);
            metrics.success(10, 0);
        }
        FleetMetrics.Counters rampUpEnd = metrics.counters();
        for (int i = 0; i < 300; i++) {          // 稳态段：300 条
            metrics.attempt(10);
            metrics.success(10, 0);
        }
        FleetRun run = new FleetRun(config, Scripts.byName("idle"), metrics,
                Duration.ofSeconds(15), Duration.ofSeconds(5), Duration.ofSeconds(10),
                rampUpEnd, 10, 10, 10, 0, true);

        assertEquals("爬坡段应只算边界之前那 100 条", 100L, run.rampUpSegment().attempts());
        assertEquals("稳态段应只算边界之后那 300 条", 300L, run.steadySegment().attempts());
        assertEquals("稳态吞吐 = 稳态请求数 / 稳态时长", 30.0, run.throughput(), 1e-9);
        assertEquals("总请求数不受分段影响", 400L, run.metrics().attempts());
    }

    /**
     * 登录样本要按边界分进两段，且<b>两段之和等于总登录数</b>：
     * 分段只该改变"样本落在哪一份"，不该丢样本。
     * <p>
     * 丢了样本的表现是"稳态登录 p95 很好看"，而真实原因是一部分登录根本没被统计 ——
     * 这种"越好看越可疑"的偏差没有任何报错，只能靠这条不变量守住。
     */
    @Test
    public void loginSamplesSplitAcrossSegmentsWithoutLoss() {
        FleetConfig config = FleetConfig.loadDefault()
                .withPlayers(3).withDuration(Duration.ofSeconds(10)).withRampUp(Duration.ofSeconds(5));
        FleetMetrics metrics = new FleetMetrics();
        metrics.loginOk(1_000, 10);
        metrics.loginOk(2_000, 10);
        FleetMetrics.Counters rampUpEnd = metrics.counters();
        metrics.markSteadyFrom(System.nanoTime() - 1_000_000L);   // 边界已经过去
        metrics.loginOk(3_000, 10);
        FleetRun run = new FleetRun(config, Scripts.byName("idle"), metrics,
                Duration.ofSeconds(15), Duration.ofSeconds(5), Duration.ofSeconds(10),
                rampUpEnd, 2, 3, 3, 0, true);

        assertEquals("爬坡段 2 个登录样本", 2L, run.rampUpSegment().loginLatency().count());
        assertEquals("稳态段 1 个登录样本", 1L, run.loginLatency().count());
        assertEquals("两段之和 = 总登录数", 3L,
                run.rampUpSegment().loginLatency().count() + run.loginLatency().count());
    }

    private static FleetRun run(int requested, int peak, int aborted, Duration configured, Duration elapsed,
                                int iterationsPerPlayer) {        FleetConfig config = FleetConfig.loadDefault()
                .withPlayers(requested)
                .withDuration(configured)
                .withIterationsPerPlayer(iterationsPerPlayer);
        FleetMetrics metrics = new FleetMetrics();
        for (int i = 0; i < aborted; i++) {
            metrics.playerAborted();
        }
        return new FleetRun(config, Scripts.byName("idle"), metrics, elapsed,
                Duration.ZERO, elapsed, FleetMetrics.Counters.zero(),
                requested, requested, peak, 0, true);
    }
}
