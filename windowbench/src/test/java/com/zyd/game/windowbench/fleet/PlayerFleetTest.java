package com.zyd.game.windowbench.fleet;

import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.windowbench.client.PbCodec;
import com.zyd.game.windowbench.client.ProtoFixtures;
import com.zyd.game.windowbench.client.StubGameServer;
import com.zyd.game.windowbench.fleet.script.BuiltinScripts;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.net.URI;
import java.time.Duration;

import static org.junit.Assert.*;

/**
 * 压测舰队的端到端回归：<b>真的建 N 条 WebSocket 连接、真的登录、真的跑业务脚本</b>，
 * 只是服务端换成了 {@link StubGameServer}。
 * <p>
 * 这条用例要证明的是这个工程最核心的承诺：<b>它能自己判断"这个玩家数承载得住"</b>。
 * 所以断言不是"没抛异常"，而是：
 * <ul>
 *   <li>每个玩家都登录成功（{@code loginsFailed == 0}）；</li>
 *   <li>脚本里每条消息都进了统计（请求数 = 玩家数 × 轮数 × 每轮消息数）；</li>
 *   <li>延迟真的有样本，且分位数单调（p50 ≤ p95 ≤ p99）；</li>
 *   <li>连不上时判定<b>不是</b> clean，并且失败被明确记成"登录失败"而不是"超时"。</li>
 * </ul>
 * 最后一条尤其重要：如果失败原因归错类，报告会把"连不上"写成"服务端卡"，
 * 调参方向就完全错了。
 */
public class PlayerFleetTest {

    /** 通用业务命令：仓库自有 user_messages.proto 里的 0_3（UserBehaviorReq/Resp）。 */
    private static final String CMD_OP = "0_3";

    private static final PlayerScript GENERIC_SCRIPT = new GenericScript();

    static {
        // 注册表在 fleet、脚本实现住在 fleet.script —— 装脚本这一步是显式的，
        // 用例在调 FleetConfig.load* / Scripts.* 之前必须先装（见 BuiltinScripts）。
        BuiltinScripts.install();
        Scripts.register(GENERIC_SCRIPT);
    }

    private static PbCodec codec;

    @BeforeClass
    public static void loadProto() {
        ProtoFixtures.assumeProtoAssetsAvailable();
        codec = PbCodec.load();
    }

    @AfterClass
    public static void report() {
        // codec 为 null = 前置的「外部 proto 产物缺失」假设让整个类跳过（见 loadProto）。
        if (codec != null) {
            System.out.println("[PlayerFleetTest] proto 描述符: " + codec.descriptorSetDir());
        }
    }

    /**
     * 通用业务脚本：登录后先发一条准备请求（不计指标），再发一条上手请求（计入指标）；
     * 每轮固定发三条 {@code 0_3}。
     */
    private static final class GenericScript implements PlayerScript {

        @Override
        public String name() {
            return "generic-read";
        }

        @Override
        public String description() {
            return "通用读型脚本：每条业务消息发 0_3，用于验证舰队统计与报告";
        }

        @Override
        public void onLoggedIn(VirtualPlayer player) throws Exception {
            player.exchangeExpect(CMD_OP, request -> request.putInt("typeId", 0), "resultConst", 1);
            player.exchangeSetupExpect(CMD_OP, request -> request.putInt("typeId", 0), "resultConst", 1);
        }

        @Override
        public void run(VirtualPlayer player) throws Exception {
            player.exchangeExpect(CMD_OP, request -> request.putInt("typeId", 1), "resultConst", 1);
            player.exchangeExpect(CMD_OP, request -> request.putInt("typeId", 2), "resultConst", 1);
            player.exchangeExpect(CMD_OP, request -> request.putInt("typeId", 3), "resultConst", 1);
        }
    }

    /**
     * 返回码字段缺失时不能按失败处理（{@code expectIfPresent} 口径）。
     * <p>
     * 有些服务的成功路径不写 {@code resultConst}、失败路径才写；压测端必须区分
     * "字段缺失"与"字段在场且不是成功值"，否则会把正常成功误判成业务失败。
     */
    @Test(timeout = 180_000L)
    public void expectIfPresentWithoutResultConstIsNotAFailure() throws Exception {
        String scriptName = "expect-if-present-omit";
        Scripts.register(expectIfPresentScript(scriptName));
        int players = 3;
        try (StubGameServer server = resultConstServer(true, 409)) {
            FleetRun run = runScript(server, scriptName, players, 1, "rec-omit");
            assertEquals("缺 resultConst 不能被算成业务失败: " + run.metrics().failureSamples(),
                    0L, run.metrics().businessErrors());
            assertEquals("不该有玩家中途退出", 0L, run.metrics().abortedPlayers());
        }
    }

    /**
     * 字段<b>在场且不是成功值</b>时必须照旧判失败 —— 否则就是"静默吞掉失败"。
     */
    @Test(timeout = 180_000L)
    public void expectIfPresentWithErrorResultConstIsStillAFailure() throws Exception {
        String scriptName = "expect-if-present-fail";
        Scripts.register(expectIfPresentScript(scriptName));
        int players = 2;
        try (StubGameServer server = resultConstServer(false, 409)) {
            FleetRun run = runScript(server, scriptName, players, 1, "rec-fail");
            assertTrue("写了 409 必须被算成业务失败", run.metrics().businessErrors() > 0);
            assertTrue("失败原因里要能看到 cmd 与返回码: " + run.metrics().failureSamples(),
                    run.metrics().failureSamples().stream()
                            .anyMatch(sample -> sample.contains(CMD_OP)
                                    && sample.contains("409")));
        }
    }

    private static PlayerScript expectIfPresentScript(String name) {
        return new PlayerScript() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return "验证 expectIfPresent 口径";
            }

            @Override
            public void run(VirtualPlayer player) throws Exception {
                player.exchangeExpectIfPresent(CMD_OP,
                        request -> request.putInt("typeId", 7), "resultConst", 1);
            }
        };
    }

    /** 对 {@code 0_3} 回指定形状的 resultConst；{@code omit=true} 时不写该字段。 */
    private static StubGameServer resultConstServer(boolean omit, int resultConst) throws Exception {
        return new StubGameServer(codec, 0, StubGameServer.DEFAULT_PATH, (cmd, request) -> {
            if (PbCodec.CMD_TEST_LOGIN.equals(cmd)) {
                return StubGameServer.loginResponse(codec, cmd, request);
            }
            if (!CMD_OP.equals(cmd)) {
                return null;
            }
            ProtobufMessage response = ProtobufMessage.create(codec.responseClass(cmd));
            if (!omit) {
                response.putInt("resultConst", resultConst);
            }
            return response;
        });
    }

    private static FleetRun runScript(StubGameServer server, String script, int players,
                                      int iterations, String accountPrefix) throws Exception {
        FleetConfig config = FleetConfig.loadDefault()
                .withPlayers(players)
                .withScript(script)
                .withIterationsPerPlayer(iterations)
                .withDuration(Duration.ofSeconds(60))
                .withLoginStaggerMs(0)
                .withThinkTimeMs(0)
                .withZoneId(1)
                .withAccountPrefix(accountPrefix)
                .withTarget("127.0.0.1", server.port(), StubGameServer.DEFAULT_PATH);
        try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
            return fleet.run(accountPrefix);
        }
    }

    /**
     * 主用例：20 个玩家跑通用读脚本，全部登录成功，指标自洽。
     */
    @Test(timeout = 180_000L)
    public void shouldRunFleetAgainstStubServer() throws Exception {
        int players = 20;
        int iterations = 5;
        try (StubGameServer server = StubGameServer.okForCommands(codec, CMD_OP)) {
            FleetConfig config = FleetConfig.loadDefault()
                    .withPlayers(players)
                    .withScript(GENERIC_SCRIPT.name())
                    .withIterationsPerPlayer(iterations)
                    .withDuration(Duration.ofSeconds(60))   // 次数优先，时长只是上限
                    .withLoginStaggerMs(1)
                    .withAccountPrefix("fleet-test")
                    .withTarget("127.0.0.1", server.port(), StubGameServer.DEFAULT_PATH);

            FleetRun run;
            try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
                run = fleet.run("t1");
            }

            assertEquals("全部玩家都应登录成功", players, run.metrics().loginsOk());
            assertEquals("不应有登录失败", 0L, run.metrics().loginsFailed());
            assertEquals("不该有超时", 0L, run.metrics().timeouts());
            assertEquals("不该有协议错", 0L, run.metrics().protocolErrors());
            assertEquals("不该有业务拒绝（桩服务器一律回 1）", 0L, run.metrics().businessErrors());
            assertEquals("不该有玩家中途退出", 0L, run.metrics().abortedPlayers());
            assertTrue("桩服务器一律回成功，不该有服务端侧退化", !run.capacityDegraded());
            assertTrue("峰值在线至少要有一个玩家，实际 " + run.peakConnectedPlayers(),
                    run.peakConnectedPlayers() > 0);

            // 这里刻意不断言 run.isClean()：iterations 模式是"每玩家跑满固定轮数"的短促测试，
            // 替身服务器每条只要几百微秒，先跑完 5 轮的玩家可能在最后一个玩家刚登录时就收工了 ——
            // 峰值在线天然可能达不到配置的玩家数（实测 20 个玩家时偶发 19/20），
            // 而 isClean() 要求峰值等于配置值，那是给"承载量结论"用的判据，不是给冒烟测试用的。
            // 按时长跑的干净路径由 idleScriptShouldHoldConnectionsWithoutSpinning 断言。

            // 每轮 3 条消息，再加每个玩家一次的上手请求（onLoggedIn 中的 exchangeExpect）。
            // onLoggedIn 里的第二条 exchangeSetupExpect 属于准备阶段，不计入业务指标。
            long expectedRequests = (long) players * (iterations * 3L + 1);
            assertEquals("脚本里每条业务消息都必须被统计到（准备阶段请求除外）",
                    expectedRequests, run.metrics().attempts());
            assertEquals("桩服务器一律回 1，应全部成功", expectedRequests, run.metrics().successes());

            LatencyHistogram latency = run.latency();
            // 延迟样本被分成"爬坡段 / 稳态段"两份直方图，所以这里断言的是<b>两段之和</b>：
            // 分段只该改变样本落在哪一份，不该让任何一条消息漏掉统计。
            assertEquals("延迟样本数应等于成功数（两段之和）", expectedRequests,
                    run.rampUpSegment().latency().count() + latency.count());
            assertTrue("延迟必须有正样本", latency.percentileMicros(0.50) > 0);
            assertTrue("p50 ≤ p95", latency.percentileMicros(0.50) <= latency.percentileMicros(0.95));
            assertTrue("p95 ≤ p99", latency.percentileMicros(0.95) <= latency.percentileMicros(0.99));
            assertTrue("p99 ≤ 最大", latency.percentileMicros(0.99) <= latency.maxMicros());

            LatencyHistogram login = run.loginLatency();
            assertEquals("登录延迟样本数应等于登录成功数（两段之和）", players,
                    run.rampUpSegment().loginLatency().count() + login.count());

            assertTrue("吞吐必须为正", run.throughput() > 0);
            assertEquals("单玩家吞吐 = 总吞吐 / 玩家数",
                    run.throughput() / players, run.requestsPerPlayerPerSecond(), 1e-9);
            assertTrue("上行字节必须为正", run.metrics().bytesSent() > 0);
            assertTrue("下行字节必须为正", run.metrics().bytesReceived() > 0);

            // 报告必须能被渲染出来，且带上关键数字（这是留底的内容）
            String report = run.render();
            assertTrue(report.contains(GENERIC_SCRIPT.name()));
            assertTrue(report.contains("吞吐"));
            assertTrue("报告必须给出判定（无论干净还是不干净）", report.contains("判定"));
            assertTrue("历史行必须与表头列数一致",
                    run.historyLine().split("\t", -1).length == FleetRun.historyHeader().split("\t", -1).length);
        }
    }

    /**
     * {@code idle} 脚本：玩家登录后不发任何业务消息。
     * <p>
     * 这条测的是"纯连接承载量"，同时验证<b>空转保护</b>真的生效 ——
     * 没有它，几十个玩家会在 while 循环里把 CPU 全部占满，让压测机自己失真。
     * 判据是：请求数必须是 0，但玩家全都登录成功且进程不卡。
     */
    @Test(timeout = 180_000L)
    public void idleScriptShouldHoldConnectionsWithoutSpinning() throws Exception {
        int players = 10;
        try (StubGameServer server = StubGameServer.loginOk(codec)) {
            FleetConfig config = FleetConfig.loadDefault()
                    .withPlayers(players)
                    .withScript("idle")
                    .withDuration(Duration.ofSeconds(3))
                    .withLoginStaggerMs(1)
                    .withAccountPrefix("idle-test")
                    .withTarget("127.0.0.1", server.port(), StubGameServer.DEFAULT_PATH);

            long start = System.currentTimeMillis();
            FleetRun run;
            try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
                run = fleet.run("t2");
            }
            long elapsed = System.currentTimeMillis() - start;

            assertEquals("idle 脚本不发业务消息", 0L, run.metrics().attempts());
            assertEquals("但玩家必须都登录成功", players, run.metrics().loginsOk());
            assertEquals("登录延迟样本数应为玩家数（爬坡段 + 稳态段）", players,
                    run.rampUpSegment().loginLatency().count() + run.loginLatency().count());
            assertEquals("桩服务器应看到全部连接", players, server.connections());
            assertTrue("应按配置的 3s 结束，实际 " + elapsed + "ms", elapsed < 30_000);

            // 按时长跑的"干净"路径（这是唯一能确定性断言 isClean() 的用例）：
            // 10 个玩家在 3 秒里全程在线（登录只要几十毫秒），没有业务请求也就没有中途退出，
            // 所以"峰值在线 = 配置玩家数 + 跑满稳态时长 + 无任何失败"三条同时成立。
            assertEquals("峰值在线必须等于配置的玩家数", players, run.peakConnectedPlayers());
            assertTrue("这一轮应当是干净的:\n" + run.render(), run.isClean());

            // 稳态窗口长度必须 ≈ 配置时长，<b>不能</b>把收尾等待算进来。
            long windowMs = run.steadyElapsed().toMillis();
            assertTrue("稳态窗口应≈配置的 3s（不含收尾等待），实际 " + windowMs + "ms",
                    windowMs >= 2_900 && windowMs <= 4_500);
        }
    }

    /**
     * 稳态窗口的长度不能把"收尾等待"算进去。
     * <p>
     * 构造方式：窗口开始后把替身服务器的应答换成"故意不回"，玩家卡在请求里直到请求超时，
     * 于是收尾必须真的等一段时间。缺陷版会把这段等待算进稳态段（1s 变 2.2s）。
     */
    @Test(timeout = 60_000L)
    public void steadyWindowLengthExcludesTeardownWait() throws Exception {
        try (StubGameServer server = StubGameServer.okForCommands(codec, CMD_OP)) {
            FleetConfig config = FleetConfig.loadDefault()
                    .withPlayers(5)
                    .withScript(GENERIC_SCRIPT.name())
                    .withDuration(Duration.ofSeconds(1))
                    .withRampUp(Duration.ZERO)
                    .withLoginStaggerMs(1)
                    .withRequestTimeout(Duration.ofMillis(1_500))
                    .withAccountPrefix("window-test")
                    .withTarget("127.0.0.1", server.port(), StubGameServer.DEFAULT_PATH);

            // 700ms 起不再应答：那时玩家已登录完并开始发业务请求，而 1s 的窗口还剩 300ms。
            Thread silencer = new Thread(() -> {
                try {
                    Thread.sleep(700);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                server.setResponder((cmd, request) -> null);
            });
            silencer.setDaemon(true);
            silencer.start();

            FleetRun run;
            try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
                run = fleet.run("t-window");
            }

            long windowMs = run.steadyElapsed().toMillis();
            assertTrue("稳态窗口应≈配置的 1s（不含收尾等待），实际 " + windowMs
                            + "ms，全程 " + run.elapsed().toMillis() + "ms",
                    windowMs <= 1_400);
            assertTrue("总耗时应当明显长于窗口 —— 否则这条用例没有真的让收尾等过，"
                            + "它就不再守得住这个缺陷（窗口 " + windowMs
                            + "ms，全程 " + run.elapsed().toMillis() + "ms）",
                    run.elapsed().toMillis() >= windowMs + 300);
        }
    }

    /**
     * 连不上时必须：每个玩家都记成<b>登录失败</b>，判定不 clean，且不能阻塞。
     * <p>
     * 这条同时验证失败分类：连不上属于"服务端不可达"，要在数秒内收敛，
     * 而不是让每个玩家都等满自己的请求超时（那会让"压测跑不出来"变成常态）。
     */
    @Test(timeout = 180_000L)
    public void shouldFailFastWhenTargetUnreachable() throws Exception {
        int players = 5;
        int deadPort;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            deadPort = probe.getLocalPort();
        }

        FleetConfig config = FleetConfig.loadDefault()
                .withPlayers(players)
                .withScript("idle")
                .withDuration(Duration.ofSeconds(2))
                .withLoginStaggerMs(0)
                .withAccountPrefix("dead-test")
                .withTarget("127.0.0.1", deadPort, StubGameServer.DEFAULT_PATH);

        long start = System.currentTimeMillis();
        FleetRun run;
        try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
            run = fleet.run("t3");
        }
        long elapsed = System.currentTimeMillis() - start;

        assertEquals("连不上时一个登录都不该成功", 0L, run.metrics().loginsOk());
        assertEquals("每个玩家都应记成登录失败", players, run.metrics().loginsFailed());
        assertEquals("连不上不该产生业务请求", 0L, run.metrics().attempts());
        assertFalse("连不上绝不能被判定为 clean:\n" + run.render(), run.isClean());
        assertTrue("应在时长附近收敛，实际 " + elapsed + "ms", elapsed < 30_000);
    }

    /**
     * 错峰登录必须真的错峰，而不是"配置了但没用"。
     * <p>
     * 判据来自<b>实测</b>的登录爬坡时间（第一个到最后一个玩家登录完成的间隔），
     * 而不是"配置里写了 20ms"。这条不成立的话，"慢启动测稳态"的整套方法论就失效了
     * —— 测出来的会是登录风暴，而不是承载量。
     */
    @Test(timeout = 180_000L)
    public void loginStaggerShouldActuallySpreadPlayers() throws Exception {
        int players = 10;
        long staggerMs = 20;
        long expectedSpread = staggerMs * (players - 1);
        long minimumSpread = expectedSpread * 4 / 5;
        try (StubGameServer server = StubGameServer.loginOk(codec)) {
            FleetConfig config = FleetConfig.loadDefault()
                    .withPlayers(players)
                    .withScript("idle")
                    .withIterationsPerPlayer(1)
                    .withDuration(Duration.ofSeconds(10))
                    .withLoginStaggerMs(staggerMs)
                    .withAccountPrefix("stagger-test")
                    .withTarget("127.0.0.1", server.port(), StubGameServer.DEFAULT_PATH);

            long span;
            try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
                fleet.run("t4");
                span = fleet.loginSpanMillis();
            }

            assertEquals("全部玩家都应登录成功", players, server.connections());
            assertTrue("登录铺开时间应接近 " + expectedSpread + "ms（错峰生效），实测 " + span
                            + "ms（下限 " + minimumSpread + "ms）",
                    span >= minimumSpread);
        }
    }

    /**
     * 错峰为 0 时（登录风暴模式）爬坡时间必须<b>明显短于</b>错峰模式。
     */
    @Test(timeout = 180_000L)
    public void zeroStaggerShouldBeMuchFasterThanStaggered() throws Exception {
        int players = 10;
        long staggeredSpan;
        long stormSpan;
        try (StubGameServer server = StubGameServer.loginOk(codec)) {
            FleetConfig staggered = FleetConfig.loadDefault()
                    .withPlayers(players).withScript("idle")
                    .withIterationsPerPlayer(1).withDuration(Duration.ofSeconds(10))
                    .withLoginStaggerMs(20).withAccountPrefix("cmp-slow")
                    .withTarget("127.0.0.1", server.port(), StubGameServer.DEFAULT_PATH);
            try (PlayerFleet fleet = new PlayerFleet(staggered, codec, Scripts.byName(staggered.script()))) {
                fleet.run("c1");
                staggeredSpan = fleet.loginSpanMillis();
            }

            FleetConfig storm = FleetConfig.loadDefault()
                    .withPlayers(players).withScript("idle")
                    .withIterationsPerPlayer(1).withDuration(Duration.ofSeconds(10))
                    .withLoginStaggerMs(0).withAccountPrefix("cmp-fast")
                    .withTarget("127.0.0.1", server.port(), StubGameServer.DEFAULT_PATH);
            try (PlayerFleet fleet = new PlayerFleet(storm, codec, Scripts.byName(storm.script()))) {
                fleet.run("c2");
                stormSpan = fleet.loginSpanMillis();
            }
        }
        assertTrue("错峰模式铺开时间(" + staggeredSpan + "ms) 应远大于风暴模式(" + stormSpan + "ms)",
                staggeredSpan > stormSpan * 3);
    }

    /**
     * 关掉重连时，连不上就必须<b>立刻</b>放弃，而不是按退避重试。
     */
    @Test(timeout = 180_000L)
    public void shouldRespectReconnectDisabled() throws Exception {
        int players = 3;
        int deadPort;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            deadPort = probe.getLocalPort();
        }
        FleetConfig noRetry = FleetConfig.loadDefault()
                .withPlayers(players)
                .withScript("idle")
                .withDuration(Duration.ofSeconds(1))
                .withLoginStaggerMs(0)
                .withReconnect(false)
                .withMaxReconnectAttempts(0)
                .withAccountPrefix("no-retry")
                .withTarget("127.0.0.1", deadPort, StubGameServer.DEFAULT_PATH);

        long start = System.currentTimeMillis();
        FleetRun run;
        try (PlayerFleet fleet = new PlayerFleet(noRetry, codec, Scripts.byName(noRetry.script()))) {
            run = fleet.run("t5");
        }
        long elapsed = System.currentTimeMillis() - start;

        assertEquals("不重连时每个玩家都只尝试一次", players, run.metrics().loginsFailed());
        assertEquals("重连计数应为 0", 0L, run.metrics().reconnects());
        assertTrue("不重连时应很快收敛，实际 " + elapsed + "ms", elapsed < 15_000);
    }

    /**
     * 舰队关闭后必须幂等且不抛异常（异常退出路径也要能收尾）。
     */
    @Test(timeout = 60_000L)
    public void closeMustBeIdempotent() throws Exception {
        try (StubGameServer server = StubGameServer.loginOk(codec)) {
            FleetConfig config = FleetConfig.loadDefault()
                    .withPlayers(2)
                    .withScript("idle")
                    .withDuration(Duration.ofSeconds(1))
                    .withTarget("127.0.0.1", server.port(), StubGameServer.DEFAULT_PATH);
            PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()));
            fleet.close();
            fleet.close();
            assertTrue("重复关闭不应抛异常", true);
        }
    }

    /**
     * 报告里的"承载量判据"必须能真的区分两种情形。
     */
    @Test(timeout = 60_000L)
    public void capacityVerdictShouldDifferBetweenHealthyAndBroken() throws Exception {
        try (StubGameServer server = StubGameServer.loginOk(codec)) {
            FleetRun healthy;
            FleetConfig good = FleetConfig.loadDefault()
                    .withPlayers(3)
                    .withScript("idle")
                    .withDuration(Duration.ofSeconds(1))
                    .withAccountPrefix("verdict-ok")
                    .withTarget("127.0.0.1", server.port(), StubGameServer.DEFAULT_PATH);
            try (PlayerFleet fleet = new PlayerFleet(good, codec, Scripts.byName(good.script()))) {
                healthy = fleet.run("t6");
            }
            assertTrue(healthy.isClean());

            int deadPort;
            try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
                deadPort = probe.getLocalPort();
            }
            FleetConfig broken = FleetConfig.loadDefault()
                    .withPlayers(3)
                    .withScript("idle")
                    .withDuration(Duration.ofSeconds(1))
                    .withAccountPrefix("verdict-bad")
                    .withTarget("127.0.0.1", deadPort, StubGameServer.DEFAULT_PATH);
            FleetRun unhealthy;
            try (PlayerFleet fleet = new PlayerFleet(broken, codec, Scripts.byName(broken.script()))) {
                unhealthy = fleet.run("t7");
            }
            assertFalse(unhealthy.isClean());
            assertTrue("历史行必须标出退化", unhealthy.historyLine().contains("DEGRADED"));
            assertTrue("健康轮次必须标 clean", healthy.historyLine().contains("clean"));
        }
    }

    /**
     * 备用目标地址：确认 URI 解析与端口计算在这条路径上也是对的。
     */
    @Test
    public void targetUriShouldReflectConfiguredParts() {
        FleetConfig config = FleetConfig.loadDefault()
                .withTarget("game.example.internal", 19100, "/gateway");
        assertEquals("ws://game.example.internal:19100/gateway", config.targetUri());
        assertEquals("game.example.internal", URI.create(config.targetUri()).getHost());
    }
}
