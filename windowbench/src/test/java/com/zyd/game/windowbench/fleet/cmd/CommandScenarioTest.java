package com.zyd.game.windowbench.fleet.cmd;

import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.windowbench.client.PbCodec;
import com.zyd.game.windowbench.client.ProtoFixtures;
import com.zyd.game.windowbench.client.StubGameServer;
import com.zyd.game.windowbench.fleet.FleetConfig;
import com.zyd.game.windowbench.fleet.FleetRun;
import com.zyd.game.windowbench.fleet.PlayerFleet;
import com.zyd.game.windowbench.fleet.Scripts;
import com.zyd.game.windowbench.fleet.script.BuiltinScripts;
import com.zyd.game.windowbench.fleet.sworn.SwornProtocol;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 端到端守 {@link CommandScenario}：把编排好的玩家行为真的压到替身服务器上，
 * 然后断言"发出去的请求"与"记账口径"。
 *
 * <h2>为什么这些用例必须走真连接（而不是只测加载）</h2>
 * 编排层最危险的缺陷不是"解析不了"，而是"跑起来之后记账错了"：
 * 探测请求被算进业务成功率、变量没有按玩家隔离、重试把失败吞掉 ——
 * 这些都只在真的发过请求、真的被拒过之后才显形，而报告上看起来一切正常。
 * 所以这里的断言全部落在 {@link StubGameServer#received} 与
 * {@link FleetRun#metrics()} 上，而不是落在"对象构造成功"上。
 */
public class CommandScenarioTest {

    static {
        // 注册表在 fleet、脚本实现住在 fleet.script —— 装脚本这一步是显式的，
        // 用例在调 FleetConfig.load* / Scripts.* 之前必须先装（见 BuiltinScripts）。
        BuiltinScripts.install();
    }

    /**
     * 有 {@code retryOn} 时：探测不计指标，收尾固定一条计入指标。
     * <p>
     * 替身服务器的行为是"前 2 次回 176012，之后回成功"，编排给 3 次重试预算，
     * 所以线上应该看到：探测 1（176012）→ 探测 2（176012）→ 探测 3（成功，提前收）→ 收尾 1 条。
     * 共 4 条请求，其中只有 1 条计入业务指标。
     */
    @BeforeClass
    public static void assumeProtoAssets() {
        ProtoFixtures.assumeProtoAssetsAvailable();
    }

    @Test
    public void retryProbesAreNotCountedButTheFinalRequestIs() throws Exception {
        PbCodec codec = PbCodec.load();
        AtomicInteger calls = new AtomicInteger();
        try (StubGameServer server = new StubGameServer(codec, 0, StubGameServer.DEFAULT_PATH,
                (cmd, request) -> {
                    if (PbCodec.CMD_TEST_LOGIN.equals(cmd)) {
                        return StubGameServer.loginResponse(codec, cmd, request);
                    }
                    ProtobufMessage response = ProtobufMessage.create(codec.responseClass(cmd));
                    response.putInt("resultConst", calls.incrementAndGet() <= 2 ? 176012 : 1);
                    return response;
                })) {

            FleetRun run = runScenario(server, codec, """
                    <player-script name="cmd-retry-probe" description="重试记账">
                        <steady>
                            <send cmd="80_0" expect="resultConst" expectValue="1"
                                  retryOn="176012" retries="3" intervalMs="1"/>
                        </steady>
                    </player-script>
                    """, 1, 1);

            assertEquals("探测 2 次 + 提前收 1 次 + 收尾 1 次 = 4 条请求",
                    4L, server.received("80_0"));
            assertEquals("只有收尾那一条计入业务请求数（探测不计）",
                    1L, run.metrics().attempts());
            assertEquals("预期内的重试不该产生业务失败", 0L, run.metrics().businessErrors());
            assertTrue("这一轮必须是干净的: " + run.degradationSummary(), run.isClean());
        }
    }

    /**
     * 重试用尽：抛真实返回码，并且<b>恰好</b>按预算发请求。
     * <p>
     * 这条守的是"重试不能把真失败伪装成偶发"：预算 2 次探测 + 1 次收尾 = 3 条，
     * 且报告里必须能看到 {@code 176012} 这个真实原因。
     */
    @Test
    public void exhaustedRetriesSurfaceTheRealResultCode() throws Exception {
        PbCodec codec = PbCodec.load();
        try (StubGameServer server = new StubGameServer(codec, 0, StubGameServer.DEFAULT_PATH,
                (cmd, request) -> {
                    if (PbCodec.CMD_TEST_LOGIN.equals(cmd)) {
                        return StubGameServer.loginResponse(codec, cmd, request);
                    }
                    ProtobufMessage response = ProtobufMessage.create(codec.responseClass(cmd));
                    response.putInt("resultConst", 176012);
                    return response;
                })) {

            FleetRun run = runScenario(server, codec, """
                    <player-script name="cmd-retry-exhausted" description="重试用尽">
                        <steady>
                            <send cmd="80_0" expect="resultConst" expectValue="1"
                                  retryOn="176012" retries="2" intervalMs="1"/>
                        </steady>
                    </player-script>
                    """, 1, 1);

            assertEquals("探测 2 次 + 收尾 1 次 = 3 条请求", 3L, server.received("80_0"));
            assertEquals("收尾那一条必须按业务失败记下来", 1L, run.metrics().businessErrors());
            assertEquals("收尾那一条也算一条业务请求", 1L, run.metrics().attempts());
            assertTrue("报告里要能看到真实返回码，实际样本: " + run.metrics().failureSamples(),
                    run.metrics().failureSamples().stream().anyMatch(sample -> sample.contains("176012")));
        }
    }

    /**
     * 不在 {@code retryOn} 清单里的返回码：立刻收尾，不浪费重试预算。
     * <p>
     * 这条守的是"重试只对'还没等到'的码生效"：把看不懂的码也拿去重试，
     * 会把真缺陷伪装成偶发（重试几次恰好过去了）。
     */
    @Test
    public void nonRetryableCodeStopsProbingImmediately() throws Exception {
        PbCodec codec = PbCodec.load();
        try (StubGameServer server = new StubGameServer(codec, 0, StubGameServer.DEFAULT_PATH,
                (cmd, request) -> {
                    if (PbCodec.CMD_TEST_LOGIN.equals(cmd)) {
                        return StubGameServer.loginResponse(codec, cmd, request);
                    }
                    ProtobufMessage response = ProtobufMessage.create(codec.responseClass(cmd));
                    response.putInt("resultConst", 176005);
                    return response;
                })) {

            FleetRun run = runScenario(server, codec, """
                    <player-script name="cmd-retry-other-code" description="不可重试的码">
                        <steady>
                            <send cmd="80_0" expect="resultConst" expectValue="1"
                                  retryOn="176012" retries="5" intervalMs="1"/>
                        </steady>
                    </player-script>
                    """, 1, 1);

            assertEquals("176005 不在重试清单里，应该只发 1 次探测 + 1 次收尾",
                    2L, server.received("80_0"));
            assertEquals(1L, run.metrics().businessErrors());
        }
    }

    /**
     * {@code store} 取出的变量能被后续步骤引用（{@code ${...}}）。
     * <p>
     * 取 {@code resultConst} 而不是某个业务字段：本用例要验的是"取数 + 插值"这条链路，
     * 用哪个字段都一样，而 {@code resultConst} 是所有响应都保证在场的那个 ——
     * 用业务字段会让用例因为"那个字段恰好不在这个响应里"而失败，
     * 那是替身服务器的问题，不是编排层的问题。
     */
    @Test
    public void storedVariableFeedsLaterParameters() throws Exception {
        PbCodec codec = PbCodec.load();
        List<Integer> observedStarts = new CopyOnWriteArrayList<>();
        try (StubGameServer server = new StubGameServer(codec, 0, StubGameServer.DEFAULT_PATH,
                (cmd, request) -> {
                    if (PbCodec.CMD_TEST_LOGIN.equals(cmd)) {
                        return StubGameServer.loginResponse(codec, cmd, request);
                    }
                    if ("80_4".equals(cmd)) {
                        observedStarts.add(request.getInt("start"));
                    }
                    ProtobufMessage response = ProtobufMessage.create(codec.responseClass(cmd));
                    response.putInt("resultConst", 1);
                    return response;
                })) {

            runScenario(server, codec, """
                    <player-script name="cmd-store" description="取数插值">
                        <steady>
                            <send cmd="80_0" expect="resultConst" expectValue="1" store="code=resultConst"/>
                            <send cmd="80_4" expect="resultConst" expectValue="1">
                                <param name="start" type="int" value="${code}"/>
                                <param name="end" type="int" value="20"/>
                            </send>
                        </steady>
                    </player-script>
                    """, 1, 1);

            assertEquals("80_4 应该收到 1 次", 1, observedStarts.size());
            assertEquals("${code} 必须解析成 80_0 响应里的 resultConst(=1)，"
                    + "解析失败会退化成字符串报错或发出别的值", Integer.valueOf(1), observedStarts.get(0));
        }
    }

    /**
     * 每玩家变量必须<b>互不串</b>。
     * <p>
     * 这条守的是 {@link CommandContext} 的并发约定：命令实例是共享的，
     * 状态只能放在每玩家上下文里。若实现把变量放到了命令对象上（很容易犯的错），
     * 多个玩家就会互相覆盖，而现象只是"参数偶尔不对" —— 单玩家用例完全发现不了。
     */
    @Test
    public void variablesArePerPlayer() throws Exception {
        PbCodec codec = PbCodec.load();
        List<Integer> observedStarts = new CopyOnWriteArrayList<>();
        try (StubGameServer server = new StubGameServer(codec, 0, StubGameServer.DEFAULT_PATH,
                (cmd, request) -> {
                    if (PbCodec.CMD_TEST_LOGIN.equals(cmd)) {
                        return StubGameServer.loginResponse(codec, cmd, request);
                    }
                    if ("80_4".equals(cmd)) {
                        observedStarts.add(request.getInt("start"));
                    }
                    ProtobufMessage response = ProtobufMessage.create(codec.responseClass(cmd));
                    response.putInt("resultConst", 1);
                    return response;
                })) {

            // 每个玩家从 80_0 的响应里取自己的 round（1），再把它当 80_4 的 start。
            // 若变量被串到共享的命令对象上，观察到的值仍会是 1，所以这里改成
            // 用 ${round}（每轮自增）做区分：第 2 轮的玩家应该发 2。
            runScenario(server, codec, """
                    <player-script name="cmd-perplayer" description="每玩家变量">
                        <steady>
                            <send cmd="80_0" expect="resultConst" expectValue="1"/>
                            <send cmd="80_4" expect="resultConst" expectValue="1">
                                <param name="start" type="int" value="${round}"/>
                                <param name="end" type="int" value="20"/>
                            </send>
                        </steady>
                    </player-script>
                    """, 3, 2);

            assertEquals("3 个玩家 × 2 轮 = 6 次 80_4", 6, observedStarts.size());
            // ${round} 是每玩家自己的轮次：3 个玩家各跑 2 轮，
            // 所以 1 与 2 各应出现 3 次。若变量被放到共享的命令对象上，
            // 计数会变成"全局累加"（1 出现 1 次、2 出现 1 次…）而不是这个形状。
            assertEquals("每个玩家都要有自己的轮次计数（不能串成全局计数）",
                    3L, observedStarts.stream().filter(value -> value == 1).count());
            assertEquals(3L, observedStarts.stream().filter(value -> value == 2).count());
        }
    }

    /**
     * 同一份行为，用 XML 编排跑出来的线上请求必须与内置脚本<b>逐 cmd 一致</b>。
     * <p>
     * 这条是"编排层可信"的核心证据：只要它成立，"用 XML 改一版再和内置脚本的数字比"
     * 这个用法才成立。它同时守住两类问题：
     * <ul>
     *   <li>编排层少发/多发一条请求（例如把 {@code await-usable} 漏掉）；</li>
     *   <li>记账口径不同（业务请求数对不上）—— 那会让两份数字无法互相解释。</li>
     * </ul>
     */
    @Test
    public void xmlScenarioMatchesBuiltInScriptOnTheWire() throws Exception {
        PbCodec codec = PbCodec.load();
        long[] builtIn;
        long builtInAttempts;
        try (StubGameServer server = StubGameServer.swornOk(codec)) {
            FleetRun run = runNamed(server, codec, "sworn-read", 2, 2);
            builtIn = cmdCounts(server);
            builtInAttempts = run.metrics().attempts();
        }

        long[] mirrored;
        long mirroredAttempts;
        try (StubGameServer server = StubGameServer.swornOk(codec)) {
            // 与内置 sworn-read 逐条对应（不带突发，突发会多出 10 条 80_0，那是刻意的差异）。
            FleetRun run = runScenario(server, codec, """
                    <player-script name="cmd-mirror-sworn-read" description="sworn-read 的编排镜像">
                        <setup>
                            <sworn-create-team/>
                            <sworn-await-usable/>
                        </setup>
                        <steady>
                            <send cmd="80_0" expect="resultConst" expectValue="1"/>
                            <send cmd="80_4" expect="resultConst" expectValue="1">
                                <param name="start" type="int" value="0"/>
                                <param name="end" type="int" value="20"/>
                            </send>
                            <send cmd="80_16" expect="resultConst" expectValue="1" expectIfPresent="true">
                                <param name="requireNum" type="int" value="10"/>
                                <param name="isBuddy" type="bool" value="false"/>
                            </send>
                        </steady>
                    </player-script>
                    """, 2, 2);
            mirrored = cmdCounts(server);
            mirroredAttempts = run.metrics().attempts();
        }

        assertSameCounts("线上请求必须逐 cmd 一致（80_2 建队 / 80_0 信息 / 80_4 榜 / 80_16 可邀请）",
                builtIn, mirrored);
        assertEquals("计入业务指标的请求数也必须一致，否则两份数字不可比",
                builtInAttempts, mirroredAttempts);
    }

    // ------------------------------------------------------------------
    // 下面是这些用例共用的脚手架（与 BackdoorScriptTest 的口径保持一致）
    // ------------------------------------------------------------------

    /** 线上请求数（按 cmd 顺序：建队 / 信息 / 榜 / 可邀请）。 */
    private static long[] cmdCounts(StubGameServer server) {
        return new long[]{
                server.received(SwornProtocol.CMD_CREATE_TEAM),
                server.received(SwornProtocol.CMD_INFO),
                server.received(SwornProtocol.CMD_TEAM_SHARDING),
                server.received(SwornProtocol.CMD_RECOMMEND)};
    }

    private static void assertSameCounts(String message, long[] expected, long[] actual) {
        assertEquals(message + "；期望 " + java.util.Arrays.toString(expected)
                        + "，实际 " + java.util.Arrays.toString(actual),
                java.util.Arrays.toString(expected), java.util.Arrays.toString(actual));
    }

    /** 加载一段内联编排、注册成脚本、按它跑一轮。 */
    private static FleetRun runScenario(StubGameServer server, PbCodec codec, String xml,
                                        int players, int iterations) throws Exception {
        CommandScenario scenario = PlayerScriptXml.parse(xml, null);
        Scripts.register(scenario);
        return runNamed(server, codec, scenario.name(), players, iterations);
    }

    /** 用指定脚本名跑一轮。 */
    private static FleetRun runNamed(StubGameServer server, PbCodec codec, String script,
                                     int players, int iterations) throws Exception {
        FleetConfig config = FleetConfig.loadDefault()
                .withPlayers(players)
                .withScript(script)
                .withIterationsPerPlayer(iterations)
                .withLoginStaggerMs(0)
                .withThinkTimeMs(0)
                .withZoneId(1)
                .withAccountPrefix("cmdxml" + script.replaceAll("[^a-zA-Z0-9]", ""))
                .withTarget("127.0.0.1", server.port(), StubGameServer.DEFAULT_PATH);
        try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
            return fleet.run("command-scenario-test");
        }
    }
}
