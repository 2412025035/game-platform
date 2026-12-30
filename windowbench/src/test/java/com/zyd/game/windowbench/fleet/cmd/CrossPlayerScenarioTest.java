package com.zyd.game.windowbench.fleet.cmd;

import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.windowbench.client.PbCodec;
import com.zyd.game.windowbench.client.ProtoFixtures;
import com.zyd.game.windowbench.client.StubGameServer;
import com.zyd.game.windowbench.fleet.FleetConfig;
import com.zyd.game.windowbench.fleet.FleetRun;
import com.zyd.game.windowbench.fleet.PlayerFleet;
import com.zyd.game.windowbench.fleet.RendezvousStat;
import com.zyd.game.windowbench.fleet.Scripts;
import com.zyd.game.windowbench.fleet.script.BuiltinScripts;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/**
 * 端到端守<b>多玩家交互</b>：同组两人完成"创建房间 → 加入房间"，跑在<b>有状态</b>的替身上。
 *
 * <h2>这些用例要证明的三件事</h2>
 * <ol>
 *   <li><b>闭环真的发生了</b>：不是"两条请求都回了成功"，而是"B 真的进入了 A 创建的房间"。
 *       后者只有从替身的<b>状态</b>里才能看出来 —— 断言"返回码是 1"在
 *       "B 加入了另一个房间"时也会通过；</li>
 *   <li><b>配对是确定的</b>：第 k 组只会和第 k 组配上（同组 key），
 *       所以"谁和谁一组"由序号决定、可复现，容量结论里不多一个随机变量；</li>
 *   <li><b>等不到人要判成前提问题</b>，而不是容量问题 —— 两者的处理方向完全相反
 *       （一个是修编排/业务前提，一个是调窗口/加机器）。</li>
 * </ol>
 */
public class CrossPlayerScenarioTest {

    /** 通用业务命令：仓库自有 user_messages.proto 里的 0_3（UserBehaviorReq/Resp）。 */
    private static final String CMD_OP = "0_3";
    private static final String CMD_READ = "0_2";
    private static final int OP_QUERY = 0;
    private static final int OP_CREATE = 1;
    private static final int ROOM_ID_BASE = 100;

    static {
        // 注册表在 fleet、脚本实现住在 fleet.script —— 装脚本这一步是显式的，
        // 用例在调 FleetConfig.load* / Scripts.* 之前必须先装（见 BuiltinScripts）。
        BuiltinScripts.install();
    }

    @BeforeClass
    public static void assumeProtoAssets() {
        ProtoFixtures.assumeProtoAssetsAvailable();
    }

    /** 带两段 setup、单通道会合、分组大小 2 的通用配对编排。 */
    private static String pairScenario(String name) {
        return """
                <player-script name="__NAME__"
                               description="多玩家交互：创建配对房间 → 加入 → 一起跑读型稳态">
                    <group size="2"/>
                    <setup>
                        <when role="leader">
                            <send cmd="0_3" expect="resultConst" expectValue="1">
                                <param name="typeId" type="int" value="1"/>
                            </send>
                            <!-- 创建响应里没有 roomId，必须另读一次查询接口取回。 -->
                            <send cmd="0_3" expect="resultConst" expectValue="1" store="roomId=typeId"/>
                            <publish channel="roomId" value="${roomId}"/>
                        </when>
                        <when role="member">
                            <take channel="roomId" into="roomId" timeoutMs="5000"/>
                            <send cmd="0_3" expect="resultConst" expectValue="1">
                                <param name="typeId" type="int" value="${roomId}"/>
                            </send>
                            <!-- 加入响应只代表受理；等查询接口确认自己在房间里。 -->
                            <send cmd="0_3" expect="resultConst" expectValue="1"
                                  retryOn="404" retries="30" intervalMs="20"/>
                        </when>
                    </setup>
                    <steady>
                        <send cmd="0_3" expect="resultConst" expectValue="1"/>
                        <send cmd="0_2" expect="resultConst" expectValue="1"/>
                        <when role="leader">
                            <send cmd="0_3" expect="resultConst" expectValue="1"/>
                        </when>
                    </steady>
                </player-script>
                """.replace("__NAME__", name);
    }

    @Test
    public void exampleScenarioFormsPairsAndStaysClean() throws Exception {
        PbCodec codec = PbCodec.load();
        RoomModel model = new RoomModel();
        int players = 4;
        String runTag = "crosspair";
        try (StubGameServer server = roomServer(codec, model)) {
            CommandScenario scenario = PlayerScriptXml.parse(pairScenario("room-pair-example"), null);
            Scripts.register(scenario);
            FleetConfig config = pairConfig(server, scenario.name(), players, 1);
            FleetRun run;
            try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
                run = fleet.run(runTag);
            }

            // iterations 短促模式不要求峰值在线等于配置值（见 PlayerFleetTest 同口径说明）：
            // 先跑完的玩家可能在最后一个玩家刚登录时就收工，峰值天然可能少 1。
            assertFalse("这一轮不能有容量退化（配对全部成功）: " + run.degradationSummary()
                            + "\n失败原因: " + run.metrics().failureSamples(),
                    run.capacityDegraded());
            assertEquals("不应有玩家中途退出", 0L, run.metrics().abortedPlayers());
            assertFalse("没有会合点等超时", run.rendezvousWaitedOut());

            // ---- 闭环真的发生了：从替身的状态里看，而不是从返回码 ----
            Map<Long, List<Long>> rooms = model.rooms();
            assertEquals("4 个玩家 / 每组 2 人 = 2 个房间", 2, rooms.size());
            rooms.values().forEach(members ->
                    assertEquals("每个房间就是 2 人", 2, members.size()));

            Map<String, Long> userIds = server.userIdByAccount();
            long u0 = userIdOf(userIds, config, runTag, 0);
            long u1 = userIdOf(userIds, config, runTag, 1);
            long u2 = userIdOf(userIds, config, runTag, 2);
            long u3 = userIdOf(userIds, config, runTag, 3);

            // 配对是"按序号同组"：0-1 一组、2-3 一组，且两组不是同一个房间。
            assertEquals("序号 0 与 1 必须同房", model.roomIdOf(u0), model.roomIdOf(u1));
            assertEquals("序号 2 与 3 必须同房", model.roomIdOf(u2), model.roomIdOf(u3));
            assertNotEquals("两组不能串成同一个房间（key 隔离）",
                    model.roomIdOf(u0), model.roomIdOf(u2));
            assertNotEquals("每个人都要真的进房", 0L, model.roomIdOf(u0));

            // ---- 会合点计数：每组的发布都被同组取走 ----
            RendezvousStat stat = onlyRendezvous(run);
            assertEquals("2 组 → 2 次发布", 2, stat.published());
            assertEquals("2 组 → 2 次取走", 2, stat.taken());
            assertEquals(0, stat.waitedOut());

            // ---- 建立闭环的请求都真的发出去了 ----
            assertEquals("每组一次创建", 2, model.createCount());
            assertEquals("每组一次加入", 2, model.joinCount());
        }
    }

    @Test
    public void waitedOutIsReportedAsSetupDegradationNotCapacity() throws Exception {
        PbCodec codec = PbCodec.load();
        // 队长只创建、<b>不发布</b> roomId；队员等 300ms 就放弃。
        // 这样"等不到人"是确定发生的，用例不必等满 20 秒。
        String xml = """
                <player-script name="cmd-pair-waited-out" description="会合点等超时">
                    <group size="2"/>
                    <setup>
                        <when role="leader">
                            <send cmd="0_3" expect="resultConst" expectValue="1">
                                <param name="typeId" type="int" value="1"/>
                            </send>
                        </when>
                        <when role="member">
                            <take channel="roomId" into="roomId" timeoutMs="300"/>
                        </when>
                    </setup>
                    <steady>
                        <send cmd="0_3" expect="resultConst" expectValue="1"/>
                    </steady>
                </player-script>
                """;

        String runTag = "crosswait";
        RoomModel model = new RoomModel();
        try (StubGameServer server = roomServer(codec, model)) {
            CommandScenario scenario = PlayerScriptXml.parse(xml, null);
            Scripts.register(scenario);
            FleetConfig config = pairConfig(server, scenario.name(), 2, 1);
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
                            .anyMatch(sample -> sample.contains("roomId")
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
        String xml = """
                <player-script name="cmd-pair-lone-leader" description="落单的队长">
                    <group size="2"/>
                    <setup>
                        <when role="leader">
                            <send cmd="0_3" expect="resultConst" expectValue="1">
                                <param name="typeId" type="int" value="1"/>
                            </send>
                            <send cmd="0_3" expect="resultConst" expectValue="1" store="roomId=typeId"/>
                            <publish channel="roomId" value="${roomId}"/>
                        </when>
                        <when role="member">
                            <take channel="roomId" into="roomId" timeoutMs="5000"/>
                            <send cmd="0_3" expect="resultConst" expectValue="1">
                                <param name="typeId" type="int" value="${roomId}"/>
                            </send>
                            <send cmd="0_3" expect="resultConst" expectValue="1"
                                  retryOn="404" retries="30" intervalMs="20"/>
                        </when>
                    </setup>
                    <steady>
                        <sleep millis="1"/>
                    </steady>
                </player-script>
                """;

        String runTag = "crosslone";
        RoomModel model = new RoomModel();
        try (StubGameServer server = roomServer(codec, model)) {
            CommandScenario scenario = PlayerScriptXml.parse(xml, null);
            Scripts.register(scenario);
            FleetConfig config = pairConfig(server, scenario.name(), 3, 1);
            FleetRun run;
            try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
                run = fleet.run(runTag);
            }

            assertFalse("没有人等超时 → 不算前提退化: " + run.degradationSummary(),
                    run.rendezvousWaitedOut());
            // 只断言"这不是<b>容量</b>失败"，不断言 isClean()：后者还包含峰值在线采样口径。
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
        // 同一份编排、同样的玩家数跑两遍，"谁和谁一组"必须完全一样 ——
        // 这是容量结论可复现的前提（配对随机的话每轮的负载形态都不同）。
        long[][] roomIds = new long[2][];
        for (int round = 0; round < 2; round++) {
            String runTag = "crossdet" + round;
            RoomModel model = new RoomModel();
            try (StubGameServer server = roomServer(codec, model)) {
                // 名字不能重复注册，所以第二遍换个名字（编排内容完全相同）。
                CommandScenario scenario = PlayerScriptXml.parse(
                        pairScenario("room-pair-r" + round), null);
                Scripts.register(scenario);
                FleetConfig config = pairConfig(server, scenario.name(), 4, 1);
                try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
                    FleetRun one = fleet.run(runTag);
                    assertFalse("第 " + round + " 遍不能有容量退化: " + one.degradationSummary()
                                    + "\n失败原因: " + one.metrics().failureSamples(),
                            one.capacityDegraded());
                    assertEquals("第 " + round + " 遍不应有玩家中途退出",
                            0L, one.metrics().abortedPlayers());
                    assertFalse("第 " + round + " 遍会合点不能等超时", one.rendezvousWaitedOut());
                }
                Map<String, Long> userIds = server.userIdByAccount();
                long[] ids = new long[4];
                for (int index = 0; index < 4; index++) {
                    ids[index] = model.roomIdOf(userIdOf(userIds, config, runTag, index));
                }
                roomIds[round] = ids;
            }
        }
        // 房间号本身每轮都会变（服务端自增），所以断言的是"分组形状"：
        // 0 与 1 同房、2 与 3 同房、两组不同房。
        for (long[] ids : roomIds) {
            assertEquals("0 与 1 同房: " + java.util.Arrays.toString(ids), ids[0], ids[1]);
            assertEquals("2 与 3 同房: " + java.util.Arrays.toString(ids), ids[2], ids[3]);
            assertNotEquals("两组不同房: " + java.util.Arrays.toString(ids), ids[0], ids[2]);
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
                pairScenario("room-pair-sweep"), null);
        Scripts.register(scenario);

        FleetRun tier1;
        try (StubGameServer server = roomServer(codec, new RoomModel())) {
            FleetConfig config = pairConfig(server, scenario.name(), 2, 1);
            try (PlayerFleet fleet = new PlayerFleet(config, codec, Scripts.byName(config.script()))) {
                tier1 = fleet.run("sweept1");
            }
            assertEquals("第一档：2 玩家 = 1 组 → 发布 1",
                    1, onlyRendezvous(tier1).published());
        }

        FleetRun tier2;
        try (StubGameServer server = roomServer(codec, new RoomModel())) {
            FleetConfig config = pairConfig(server, scenario.name(), 4, 1);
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
        assertFalse("第一档不能有容量退化: " + tier1.degradationSummary(), tier1.capacityDegraded());
        assertEquals("第一档不应有玩家中途退出", 0L, tier1.metrics().abortedPlayers());
        assertFalse(tier1.rendezvousWaitedOut());
    }

    // ------------------------------------------------------------------
    // 脚手架
    // ------------------------------------------------------------------

    /**
     * 通用有状态"房间"模型：支持查询（typeId=0）、创建（typeId=1）、加入（typeId=房间号）。
     * <p>
     * 只模拟多玩家交互需要的最小状态：创建记到用户名下、加入把成员挂到房间上、
     * 查询只在真的在房间里时回成功。这样"B 进了 A 的房间"只能靠真实状态证明。
     */
    static final class RoomModel {
        private final Map<Long, Long> roomIdByUser = new ConcurrentHashMap<>();
        private final Map<Long, List<Long>> membersByRoom = new ConcurrentHashMap<>();
        private final AtomicLong nextRoomId = new AtomicLong(ROOM_ID_BASE);
        private final AtomicInteger creates = new AtomicInteger();
        private final AtomicInteger joins = new AtomicInteger();

        ProtobufMessage respond(PbCodec codec, StubGameServer.RequestContext ctx) {
            String cmd = ctx.cmd();
            if (PbCodec.CMD_TEST_LOGIN.equals(cmd)) {
                return StubGameServer.loginResponse(codec, cmd, ctx.request(), ctx.userId());
            }
            ProtobufMessage response = ProtobufMessage.create(codec.responseClass(cmd));
            if (CMD_READ.equals(cmd)) {
                response.putInt("resultConst", 1);
                return response;
            }
            if (!CMD_OP.equals(cmd)) {
                return null;
            }
            int op = ctx.request().getInt("typeId");
            if (op == OP_CREATE) {
                create(ctx, response);
            } else if (op == OP_QUERY) {
                query(ctx, response);
            } else if (op >= ROOM_ID_BASE) {
                join(ctx, op, response);
            } else {
                response.putInt("resultConst", 404);
            }
            return response;
        }

        private void create(StubGameServer.RequestContext ctx, ProtobufMessage response) {
            long roomId = nextRoomId.incrementAndGet();
            roomIdByUser.put(ctx.userId(), roomId);
            membersByRoom.put(roomId, new CopyOnWriteArrayList<>(List.of(ctx.userId())));
            creates.incrementAndGet();
            // 与很多服务端接口一致：创建响应只回成功码，不直接回新 id。
            response.putInt("resultConst", 1);
        }

        private void query(StubGameServer.RequestContext ctx, ProtobufMessage response) {
            Long roomId = roomIdByUser.get(ctx.userId());
            if (roomId == null) {
                response.putInt("resultConst", 404);
                return;
            }
            response.putInt("resultConst", 1);
            response.putInt("typeId", roomId.intValue());
        }

        private void join(StubGameServer.RequestContext ctx, long roomId, ProtobufMessage response) {
            List<Long> members = membersByRoom.get(roomId);
            if (members == null) {
                response.putInt("resultConst", 404);
                return;
            }
            if (members.size() >= 2) {
                response.putInt("resultConst", 409);
                return;
            }
            roomIdByUser.put(ctx.userId(), roomId);
            members.add(ctx.userId());
            joins.incrementAndGet();
            response.putInt("resultConst", 1);
            response.putInt("typeId", (int) roomId);
        }

        Map<Long, List<Long>> rooms() {
            Map<Long, List<Long>> out = new TreeMap<>();
            membersByRoom.forEach((roomId, members) -> out.put(roomId, List.copyOf(members)));
            return out;
        }

        long roomIdOf(long userId) {
            Long roomId = roomIdByUser.get(userId);
            return roomId == null ? 0L : roomId;
        }

        int createCount() {
            return creates.get();
        }

        int joinCount() {
            return joins.get();
        }
    }

    private static StubGameServer roomServer(PbCodec codec, RoomModel model) throws Exception {
        StubGameServer server = new StubGameServer(codec, 0, StubGameServer.DEFAULT_PATH,
                (cmd, request) -> null);
        server.setResponder(ctx -> model.respond(codec, ctx));
        return server;
    }

    /**
     * 账号名 → userId。
     * <p>
     * 用 {@link FleetConfig#accountOf} 而不是自己拼格式：账号名的格式是舰队的实现细节，
     * 抄一份到用例里会在格式变化时静默失效。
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
     */
    private static RendezvousStat onlyRendezvous(FleetRun run) {
        List<RendezvousStat> stats = run.rendezvousStats();
        assertEquals("这一轮只有一个通道: " + stats, 1, stats.size());
        return stats.get(0);
    }

    private static FleetConfig pairConfig(StubGameServer server, String script, int players,
                                          int iterations) {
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
