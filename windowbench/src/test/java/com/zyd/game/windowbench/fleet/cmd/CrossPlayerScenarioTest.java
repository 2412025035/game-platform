package com.zyd.game.windowbench.fleet.cmd;

import com.zyd.game.windowbench.client.PbCodec;
import com.zyd.game.windowbench.client.ProtoFixtures;
import com.zyd.game.windowbench.client.StubGameServer;
import com.zyd.game.windowbench.fleet.FleetConfig;
import com.zyd.game.windowbench.fleet.FleetRun;
import com.zyd.game.windowbench.fleet.PlayerFleet;
import com.zyd.game.windowbench.fleet.RendezvousStat;
import com.zyd.game.windowbench.fleet.Scripts;
import com.zyd.game.windowbench.fleet.script.BuiltinScripts;
import com.zyd.game.windowbench.fleet.sworn.SwornProtocol;
import org.junit.BeforeClass;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * 端到端守<b>多玩家交互</b>：A 建队 → B 申请加入 → A 同意，跑在<b>有状态</b>的替身上。
 *
 * <h2>这些用例要证明的三件事</h2>
 * <ol>
 *   <li><b>闭环真的发生了</b>：不是"两条请求都回了成功"，而是"B 的队号变成了 A 的队号"。
 *       后者只有从替身的<b>状态</b>里才能看出来 —— 断言"返回码是 1"在
 *       "B 申请了一个别的队"时也会通过；</li>
 *   <li><b>配对是确定的</b>：第 k 组只会和第 k 组配上（同组 key），
 *       所以"谁和谁一队"由序号决定、可复现，容量结论里不多一个随机变量；</li>
 *   <li><b>等不到人要判成前提问题</b>，而不是容量问题 —— 两者的处理方向完全相反
 *       （一个是修编排/业务前提，一个是调窗口/加机器）。</li>
 * </ol>
 */
public class CrossPlayerScenarioTest {

    static {
        // 注册表在 fleet、脚本实现住在 fleet.script —— 装脚本这一步是显式的，
        // 用例在调 FleetConfig.load* / Scripts.* 之前必须先装（见 BuiltinScripts）。
        BuiltinScripts.install();
    }

    /** 示例编排文件：4 个玩家 = 2 组，两个角色都跑完 setup 后一起跑读型稳态。 */
    private static final Path EXAMPLE =
            Path.of("src", "main", "resources", "windowbench", "scenarios", "sworn-team-pair.xml");

    @BeforeClass
    public static void assumeProtoAssets() {
        ProtoFixtures.assumeProtoAssetsAvailable();
    }

    @Test
    public void exampleScenarioFormsPairsAndStaysClean() throws Exception {
        PbCodec codec = PbCodec.load();
        assertTrue("示例编排必须存在（工作目录应当是模块目录）: " + EXAMPLE.toAbsolutePath(),
                Files.isRegularFile(EXAMPLE));

        int players = 4;
        String runTag = "crosspair";
        try (StubGameServer server = StubGameServer.swornTeamPair(codec)) {
            CommandScenario scenario = PlayerScriptXml.load(EXAMPLE);
            Scripts.register(scenario);
            FleetConfig config = pairConfig(server, scenario.name(), players, 1, runTag);
            FleetRun run;
            try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
                run = fleet.run(runTag);
            }

            assertTrue("这一轮必须是干净的（配对全部成功、稳态跑满）: " + run.degradationSummary()
                            + "\n失败原因: " + run.metrics().failureSamples(),
                    run.isClean());
            assertFalse("没有会合点等超时", run.rendezvousWaitedOut());

            // ---- 闭环真的发生了：从替身的状态里看，而不是从返回码 ----
            Map<Long, List<Long>> teams = server.swornTeams();
            assertEquals("4 个玩家 / 每组 2 人 = 2 个队", 2, teams.size());
            teams.values().forEach(members ->
                    assertEquals("结义小队就是 2 人（服务端 MAX_TEAM_PEOPLE_NUM）", 2, members.size()));

            Map<String, Long> userIds = server.userIdByAccount();
            long u0 = userIdOf(userIds, config, runTag, 0);
            long u1 = userIdOf(userIds, config, runTag, 1);
            long u2 = userIdOf(userIds, config, runTag, 2);
            long u3 = userIdOf(userIds, config, runTag, 3);

            // 配对是"按序号同组"：0-1 一队、2-3 一队，且两个队不是同一个队。
            assertEquals("序号 0 与 1 必须同队", server.swornTeamIdOf(u0), server.swornTeamIdOf(u1));
            assertEquals("序号 2 与 3 必须同队", server.swornTeamIdOf(u2), server.swornTeamIdOf(u3));
            assertNotEquals("两组不能串成同一个队（key 隔离）",
                    server.swornTeamIdOf(u0), server.swornTeamIdOf(u2));
            assertNotEquals("每个人都要真的进队", 0L, server.swornTeamIdOf(u0));

            // ---- 会合点计数：每组的发布都被同组取走 ----
            RendezvousStat stat = onlyRendezvous(run);
            assertEquals("2 组 → 2 次发布", 2, stat.published());
            assertEquals("2 组 → 2 次取走", 2, stat.taken());
            assertEquals(0, stat.waitedOut());

            // ---- 两条路径的请求都真的发出去了 ----
            assertEquals("每个 member 一次申请", 2, server.received(SwornProtocol.CMD_REQUEST_JOIN));
            assertEquals("每个 leader 一次同意", 2, server.received(SwornProtocol.CMD_ACCEPT_JOIN));
            assertEquals("每个 leader 一次建队", 2, server.received(SwornProtocol.CMD_CREATE_TEAM));
        }
    }

    @Test
    public void waitedOutIsReportedAsSetupDegradationNotCapacity() throws Exception {
        PbCodec codec = PbCodec.load();
        // 队长只建队、<b>不发布</b>队号；队员等 300ms 就放弃。
        // 这样"等不到人"是确定发生的，用例不必等满 20 秒。
        String xml = """
                <player-script name="cmd-pair-waited-out" description="会合点等超时">
                    <group size="2"/>
                    <setup>
                        <when role="leader">
                            <sworn-create-team/>
                        </when>
                        <when role="member">
                            <take channel="teamId" into="teamId" timeoutMs="300"/>
                        </when>
                    </setup>
                    <steady>
                        <send cmd="80_0" expect="resultConst" expectValue="1"/>
                    </steady>
                </player-script>
                """;

        String runTag = "crosswait";
        try (StubGameServer server = StubGameServer.swornTeamPair(codec)) {
            CommandScenario scenario = PlayerScriptXml.parse(xml, null);
            Scripts.register(scenario);
            FleetConfig config = pairConfig(server, scenario.name(), 2, 1, runTag);
            FleetRun run;
            try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
                run = fleet.run(runTag);
            }

            assertTrue("等超时必须能被判定看到", run.rendezvousWaitedOut());
            assertFalse("这一轮不能算干净", run.isClean());
            assertFalse("等超时不是容量问题（没有超时/断连/登录失败）: "
                    + run.degradationSummary(), run.capacityDegraded());
            assertTrue("它属于前提问题（setupDegraded）", run.setupDegraded());
            assertTrue("退化摘要里要点名会合点: " + run.degradationSummary(),
                    run.degradationSummary().contains("会合点等超时"));

            String report = run.render();
            assertTrue("报告里要有「多玩家交互」块:\n" + report, report.contains("── 多玩家交互 ──"));
            assertTrue("要打出等超时的次数:\n" + report, report.contains("等超时 1"));
            assertTrue("判定里要说明这不是容量问题:\n" + report,
                    report.contains("有取用方等超时"));

            // 失败原因必须点名通道 —— 只说"取不到值"的话，读的人分不清是这一组的问题
            // 还是所有组都在等（两者的处理方向完全不同）。
            assertTrue("失败原因要点名通道与分组: " + run.metrics().failureSamples(),
                    run.metrics().failureSamples().stream()
                            .anyMatch(sample -> sample.contains("teamId")
                                    && sample.contains("分组")));
        }
    }

    @Test
    public void loneLeaderPublishingIsNotTreatedAsFailure() throws Exception {
        PbCodec codec = PbCodec.load();
        // 3 个玩家 / 每组 2 人 = 1 个完整组 + 1 个落单的队长。
        // 落单队长的发布<b>不会</b>被取走，但没有任何人在等它 ——
        // 所以这不是错（判定只看 waitedOut），只是要在计划里说清楚，
        // 否则"发布 2 / 取走 1"会被读成"有玩家掉队"。
        //
        // 稳态刻意只写 sleep：这条用例要验的是"发布 > 取走 不算失败"这一个性质，
        // 所以不能让"没配上对的那一半玩家"因为读不到结义数据而掉队（那会把水搅浑）。
        String xml = """
                <player-script name="cmd-pair-lone-leader" description="落单的队长">
                    <group size="2"/>
                    <setup>
                        <when role="leader">
                            <sworn-create-team/>
                            <send cmd="80_0" expect="resultConst" expectValue="1"
                                  storeLong="teamId=swornTeamId"/>
                            <publish channel="teamId" value="${teamId}"/>
                        </when>
                        <when role="member">
                            <take channel="teamId" into="teamId" timeoutMs="5000"/>
                            <send cmd="80_15" expect="resultConst" expectValue="1">
                                <param name="requestTeamId" type="long" value="${teamId}"/>
                            </send>
                        </when>
                    </setup>
                    <steady>
                        <sleep millis="1"/>
                    </steady>
                </player-script>
                """;

        String runTag = "crosslone";
        try (StubGameServer server = StubGameServer.swornTeamPair(codec)) {
            CommandScenario scenario = PlayerScriptXml.parse(xml, null);
            Scripts.register(scenario);
            FleetConfig config = pairConfig(server, scenario.name(), 3, 1, runTag);
            FleetRun run;
            try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
                run = fleet.run(runTag);
            }

            assertFalse("没有人等超时 → 不算前提退化: " + run.degradationSummary(),
                    run.rendezvousWaitedOut());
            // 只断言"这不是<b>容量</b>失败"，不断言 isClean()。
            //
            // isClean() 还包含"峰值在线 == 配置玩家数"，而那是压测端的采样口径：
            // 2026-10-26 实测它在 9 模块全量构建的负载下偶发 peak 2/3（三个玩家其实都连上了，
            // 只是采样没赶上），于是这条用例在"单跑绿、全量负载红"之间摇摆 ——
            // 而它要验的性质是"发布 > 取走 不算失败"（见上面的注释），与峰值采样无关。
            // 判据：**断言要对着用例名里那个性质，不要顺手套一个更宽的组合判据** ——
            // 宽判据把无关的抖动引进来，失败时又指向不到原因。
            assertFalse("发布 > 取走 不算容量退化: " + run.degradationSummary(), run.capacityDegraded());
            RendezvousStat stat = onlyRendezvous(run);
            assertEquals("2 个 leader 各发布一次", 2, stat.published());
            assertEquals("只有完整组的 member 取走一次", 1, stat.taken());
            assertEquals(0, stat.waitedOut());

            assertTrue("计划里必须点出落单的那一组，否则「发布 2 / 取走 1」会被读成掉队: "
                            + scenario.detail(),
                    scenario.detail().contains("最后一个组不完整"));
        }
    }

    @Test
    public void pairingIsDeterministicAcrossRuns() throws Exception {
        PbCodec codec = PbCodec.load();
        // 同一份编排、同样的玩家数跑两遍，"谁和谁一队"必须完全一样 ——
        // 这是容量结论可复现的前提（配对随机的话每轮的负载形态都不同）。
        long[][] teamIds = new long[2][];
        for (int round = 0; round < 2; round++) {
            String runTag = "crossdet" + round;
            try (StubGameServer server = StubGameServer.swornTeamPair(codec)) {
                // 名字不能重复注册，所以第二遍换个名字（编排内容完全相同）。
                CommandScenario renamed = PlayerScriptXml.parse(
                        Files.readString(EXAMPLE, java.nio.charset.StandardCharsets.UTF_8)
                                .replace("name=\"sworn-team-pair\"",
                                        "name=\"sworn-team-pair-r" + round + "\""),
                        EXAMPLE);
                Scripts.register(renamed);
                FleetConfig config = pairConfig(server, renamed.name(), 4, 1, runTag);
                try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
                    FleetRun one = fleet.run(runTag);
                    assertTrue("第 " + round + " 遍必须干净: " + one.degradationSummary()
                                    + "\n失败原因: " + one.metrics().failureSamples(),
                            one.isClean());
                }
                Map<String, Long> userIds = server.userIdByAccount();
                long[] ids = new long[4];
                for (int index = 0; index < 4; index++) {
                    ids[index] = server.swornTeamIdOf(userIdOf(userIds, config, runTag, index));
                }
                teamIds[round] = ids;
            }
        }
        // 队号本身每轮都会变（服务端自增），所以断言的是"分组形状"：
        // 0 与 1 同队、2 与 3 同队、两组不同队。
        for (long[] ids : teamIds) {
            assertEquals("0 与 1 同队: " + java.util.Arrays.toString(ids), ids[0], ids[1]);
            assertEquals("2 与 3 同队: " + java.util.Arrays.toString(ids), ids[2], ids[3]);
            assertNotEquals("两组不同队: " + java.util.Arrays.toString(ids), ids[0], ids[2]);
        }
    }

    @Test
    public void sweepTiersDoNotLeakRendezvousCountsIntoEarlierReports() throws Exception {
        PbCodec codec = PbCodec.load();
        // --sweep 的多个档位共用<b>同一份编排对象</b>（PlayerFleet 只按名字取脚本），
        // 而每档开跑时会 resetCounters()。所以 FleetRun 必须在构造时把会合点快照下来 ——
        // 否则第一档的报告会显示第二档的数，第一档"配对失败"的判定也会被重置抹掉，
        // 而 CapacityReport 正是在<b>全部档位跑完之后</b>才用这些对象下结论的。
        CommandScenario scenario = PlayerScriptXml.parse(
                Files.readString(EXAMPLE, java.nio.charset.StandardCharsets.UTF_8)
                        .replace("name=\"sworn-team-pair\"", "name=\"sworn-team-pair-sweep\""),
                EXAMPLE);
        Scripts.register(scenario);

        FleetRun tier1;
        try (StubGameServer server = StubGameServer.swornTeamPair(codec)) {
            FleetConfig config = pairConfig(server, scenario.name(), 2, 1, "sweept1");
            try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
                tier1 = fleet.run("sweept1");
            }
            assertEquals("第一档：2 玩家 = 1 组 → 发布 1",
                    1, onlyRendezvous(tier1).published());
        }

        FleetRun tier2;
        try (StubGameServer server = StubGameServer.swornTeamPair(codec)) {
            FleetConfig config = pairConfig(server, scenario.name(), 4, 1, "sweept2");
            try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
                tier2 = fleet.run("sweept2");
            }
        }

        // 第二档跑过之后，第一档的快照必须还是它自己的数。
        assertEquals("第一档的发布数不能因为第二档跑过而变化",
                1, onlyRendezvous(tier1).published());
        assertEquals("第一档的取走数同理", 1, onlyRendezvous(tier1).taken());
        assertEquals("第二档：4 玩家 = 2 组 → 发布 2", 2, onlyRendezvous(tier2).published());
        // 判定也必须稳定 —— 这一条才是真正危险的：判定被污染会静默改变承载量结论。
        assertTrue("第一档的判定必须稳定: " + tier1.degradationSummary(), tier1.isClean());
        assertFalse(tier1.rendezvousWaitedOut());
    }

    // ------------------------------------------------------------------
    // 脚手架
    // ------------------------------------------------------------------

    /**
     * 账号名 → userId。
     * <p>
     * 用 {@link FleetConfig#accountOf} 而不是自己拼格式：账号名的格式是舰队的实现细节，
     * 抄一份到用例里会在格式变化时静默失效（用例查不到 userId → 断言变成"没进队"，
     * 而看起来像闭环失败）。
     */
    private static long userIdOf(Map<String, Long> userIds, FleetConfig config, String runTag,
                                int index) {
        String account = config.accountOf(index, runTag);
        Long userId = userIds.get(account);
        assertTrue("桩里没有账号 " + account + " 的 userId（实际有 " + userIds.keySet() + "）",
                userId != null);
        return userId;
    }

    /**
     * 这一轮唯一的会合点。
     * <p>
     * 用 {@link FleetRun#rendezvousStats()}（构造时的<b>快照</b>）而不是回查脚本：
     * 报告里显示的就是快照，用例要断言的是"报告里那个数"，
     * 回查脚本会在"多档位共用一份编排"时给出与报告不同的值。
     */
    private static RendezvousStat onlyRendezvous(FleetRun run) {
        List<RendezvousStat> stats = run.rendezvousStats();
        assertEquals("这一轮只有一个通道: " + stats, 1, stats.size());
        return stats.get(0);
    }

    private static FleetConfig pairConfig(StubGameServer server, String script, int players,
                                          int iterations, String runTag) {
        return FleetConfig.loadDefault()
                .withPlayers(players)
                .withScript(script)
                .withIterationsPerPlayer(iterations)
                .withLoginStaggerMs(0)
                .withThinkTimeMs(0)
                .withZoneId(1)
                .withAccountPrefix("crosspair")
                .withTarget("127.0.0.1", server.port(), StubGameServer.DEFAULT_PATH);
    }
}
