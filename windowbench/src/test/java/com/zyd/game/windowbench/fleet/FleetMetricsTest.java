package com.zyd.game.windowbench.fleet;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 成功率口径的回归：<b>传输成功率</b>与<b>业务成功率</b>必须分开，且业务被拒要拉低后者。
 * <p>
 * 守的是一次真实报告自相矛盾：真服实测输出
 * <pre>{@code
 * 请求总数      : 110（成功 110）
 * 成功率        : 100.000%
 * 协议错 / 业务 : 0 / 100
 * }</pre>
 * 三个数放在一起是矛盾的 —— 100 条业务被拒，成功率却是 100%。根因是
 * {@code VirtualPlayer.exchangeRaw} 在"传输+解码成功"时就记了一次成功，
 * 而业务返回码是在 {@code exchangeExpect} 里才校验的，所以被拒的请求同时进了
 * {@code successes} 和 {@code businessErrors}。
 * <p>
 * 这个口径错误的危害不是"数字不好看"，而是<b>结论方向反了</b>：
 * 读报告的人看到"成功率 100%"会以为这一轮跑得很好，而实际上是每个玩家第一条业务就被拒、
 * 整轮负载根本没成立。所以现在报告里同时给两个数，并明确写清哪个才是判承载量该看的。
 * <p>
 * 用例里的数字（110 次请求、100 次业务拒绝）直接取自那次真实运行，不是编的。
 */
public class FleetMetricsTest {

    /**
     * 传输成功但业务被拒时：传输成功率 100%，业务成功率必须按业务拒绝数扣掉。
     */
    @Test
    public void businessSuccessRateExcludesBusinessRejections() {
        FleetMetrics metrics = new FleetMetrics();
        long attempts = 110;
        long businessRejections = 100;
        for (long i = 0; i < attempts; i++) {
            metrics.attempt(10L);
            metrics.success(20L, 0L);
        }
        for (long i = 0; i < businessRejections; i++) {
            metrics.failure(FleetMetrics.FailureKind.BUSINESS);
        }

        assertEquals("传输成功率：所有响应都收到了，就是 100%", 1.0,
                metrics.transportSuccessRate(), 1e-9);
        assertEquals("业务成功率必须把 100 条业务拒绝扣掉", (attempts - businessRejections) / (double) attempts,
                metrics.businessSuccessRate(), 1e-9);
        assertEquals("两个数不能相等 —— 相等就说明业务拒绝没被算进成功率",
                false, metrics.transportSuccessRate() == metrics.businessSuccessRate());
    }

    /**
     * 超时/断连/协议错也要计在业务成功率的分母里且不算成功。
     * <p>
     * 这几种失败发生在传输阶段，{@code successes} 里本来就没有它们，
     * 但分母用的是"发出数"，所以业务成功率同样会被拉低 —— 这是想要的语义：
     * 服务端没在超时内响应，就是没有成功服务这条请求。
     */
    @Test
    public void businessSuccessRateCountsTransportFailuresAsFailures() {
        FleetMetrics metrics = new FleetMetrics();
        for (int i = 0; i < 10; i++) {
            metrics.attempt(10L);
        }
        metrics.success(20L, 0L);
        metrics.failure(FleetMetrics.FailureKind.TIMEOUT);
        metrics.failure(FleetMetrics.FailureKind.DISCONNECTED);
        metrics.failure(FleetMetrics.FailureKind.PROTOCOL);
        metrics.failure(FleetMetrics.FailureKind.BUSINESS);

        assertEquals("10 条发出，4 条不算成功 → 6/10", 0.6, metrics.businessSuccessRate(), 1e-9);
        assertEquals("传输成功只有 1 条 → 1/10", 0.1, metrics.transportSuccessRate(), 1e-9);
    }

    /**
     * 一条请求都没发出时不能除以 0（{@code idle} 类脚本、或玩家在建连阶段就全失败）。
     */
    @Test
    public void ratesAreZeroWithoutRequests() {
        FleetMetrics metrics = new FleetMetrics();
        assertEquals(0.0, metrics.transportSuccessRate(), 1e-9);
        assertEquals(0.0, metrics.businessSuccessRate(), 1e-9);
    }

    /**
     * 失败数不能超过发出数，否则业务成功率会变成负数 ——
     * 那是口径写错（例如重复记失败）的信号，不该被静默夹到 0。
     */
    @Test
    public void businessSuccessRateNeverGoesNegative() {
        FleetMetrics metrics = new FleetMetrics();
        metrics.attempt(10L);
        metrics.success(20L, 0L);
        metrics.failure(FleetMetrics.FailureKind.BUSINESS);
        metrics.failure(FleetMetrics.FailureKind.BUSINESS);

        assertEquals("失败数超过发出数时夹到 0，不返回负数", 0.0, metrics.businessSuccessRate(), 1e-9);
    }

    /**
     * 失败原因的去重键必须<b>跨玩家稳定</b>：同一成因、不同账号只能算一条。
     * <p>
     * <b>为什么值得单测（2026-09-29 实测）</b>：去重键就是原因文本，而脚本抛异常时常会顺手
     * 带上账号便于定位。账号每个玩家都不同 → 每个玩家都算一条新原因 → 报告里刷出
     * {@code MAX_FAILURE_SAMPLES}(20) 条一模一样的行，把样本上限吃满，
     * 而真正要看的"哪个 cmd / 哪种成因"反而被淹没。
     * 实测：{@code sworn-write} 20 玩家一轮，同一成因（建队后一直回 176005）被记成 20 条。
     * <p>
     * 治本是脚本不把易变数据写进异常消息（账号进日志），这里是第二道防线 ——
     * 让"报告可读"不依赖每个脚本作者都记得那条约定。
     */
    @Test
    public void failureCauseDedupIgnoresPerPlayerAccount() {
        FleetMetrics metrics = new FleetMetrics();
        metrics.recordFailureCause(new IllegalStateException(
                "建队后等了 10 次（每次 200ms）仍回 176005，account=swpk2-0929134448-000001"));
        metrics.recordFailureCause(new IllegalStateException(
                "建队后等了 10 次（每次 200ms）仍回 176005，account=swpk2-0929134448-000019"));
        metrics.recordFailureCause(
                "登录被拒绝: resultConst=2006, resultMsg=被抢先登录，请重试。 account=swpk2-0929134448-000007");

        assertEquals("同一成因、不同账号必须只算一条: " + metrics.failureSamples(),
                2, metrics.failureSamples().size());
        assertTrue("占位符要保留字段名，便于看出原消息里带过账号: " + metrics.failureSamples(),
                metrics.failureSamples().stream().anyMatch(s -> s.contains("account=<省略>")));
    }

    /**
     * 规范化只吃掉易变字段，不能把原因本身也吃掉 —— 否则不同成因会被误并成一条。
     */
    @Test
    public void failureCauseDedupKeepsDistinctCausesApart() {
        FleetMetrics metrics = new FleetMetrics();
        metrics.recordFailureCause(new IllegalStateException("建队后仍回 176005，account=a-1"));
        metrics.recordFailureCause(new IllegalStateException("等待小队生效时拿到非预期返回码 176012，account=a-2"));

        assertEquals("成因不同必须各算一条: " + metrics.failureSamples(),
                2, metrics.failureSamples().size());
    }

    /**
     * <b>并发登录的样本不能丢</b>（2026-10-19 实测踩到）。
     * <p>
     * {@link LatencyHistogram} 的设计是"每个玩家各写各的、最后合并"（见它的类注释），
     * {@code record} 里的 {@code counts[i]++} / {@code total++} 都不是原子的。而登录延迟是全舰队
     * <b>唯一</b>在多个玩家线程里直接写同一份直方图的路径 —— 不串行化就会丢样本。
     * <p>
     * 现场：{@code PlayerFleetTest.idleScriptShouldHoldConnectionsWithoutSpinning} 在全量构建里
     * 偶发失败（{@code loginsOk=10} 但登录直方图只有 9 个样本），单独跑该用例 3/3 通过。
     * 本用例把那个"偶发"变成确定性断言：8 线程各记 2 万次，一个都不能少。
     * <p>
     * <b>敏感性</b>：去掉 {@code FleetMetrics.loginOk} 里的 {@code loginLock}，本用例会少几百到几千个样本。
     */
    @Test
    public void concurrentLoginSamplesAreNotLost() throws Exception {
        FleetMetrics metrics = new FleetMetrics();
        int threads = 8;
        int perThread = 20_000;
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> workers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            Thread worker = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < perThread; i++) {
                    metrics.loginOk(100, 10);
                }
            }, "login-metrics-" + t);
            worker.start();
            workers.add(worker);
        }
        start.countDown();
        for (Thread worker : workers) {
            worker.join(60_000);
        }

        long expected = (long) threads * perThread;
        assertEquals("登录样本数必须等于调用次数（并发写同一份直方图会丢样本）",
                expected, metrics.loginLatency().count());
        assertEquals("登录成功计数也必须一个不少", expected, metrics.loginsOk());
    }
}
