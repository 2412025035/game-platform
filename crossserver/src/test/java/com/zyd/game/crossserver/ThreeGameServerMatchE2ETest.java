package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.gameserver.crossserver.CrossServerRouterGatewayConfig;
import com.zyd.game.misc.match.RedisMatchQueueStore;
import com.zyd.game.misc.match.StoredMatchIntent;
import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.redis.RedisManager;
import com.zyd.game.redis.RedisNode;
import com.zyd.game.redis.RedisNodeSpec;
import com.zyd.game.rpc.crossserver.CrossServerClient;
import com.zyd.game.rpc.match.MatchCalls;
import com.zyd.game.rpc.match.RoomCalls;
import com.zyd.game.rpc.match.RoomEnterCodec;
import com.zyd.game.rpc.match.RoomEnterRequest;
import com.zyd.game.rpc.warzone.PlacementControlClient;
import com.zyd.game.rpc.warzone.store.JdbcCrossNodeStore;
import com.zyd.game.rpc.warzone.store.JdbcShardLeaseStore;

/**
 * <b>三台真游戏服 + 真跨服节点 + 真控制面 + 真库/Redis 的多进程验收</b>（P1/P2 的最后一格）。
 *
 * <h2>拓扑（全部独立 JVM）</h2>
 * <ul>
 *   <li>三台「游戏服」进程（{@link GameServerMatchFlowProbe}）：区服 1/2/3、玩家 1001/1002/1003，
 *       各自跑生产 {@code CrossServerRouterGateway} + {@code PeerService} + {@code MatchFlowService}
 *       + {@code PeerMatchOperation}/{@code PeerRoomPushOperation}；</li>
 *   <li>{@code room} 用途：主节点 {@code room-a} + 备机 {@code room-b}（单组 = 区服 1/2/3 同组）；</li>
 *   <li>{@code match} 用途：主节点 {@code match-a}（单组）；</li>
 *   <li>控制面：真 {@code WarZonePublishProcess}（查询 + 控制 + 看门狗，同一端口服务全部用途）；</li>
 *   <li>真 MySQL（{@code platform_test_warzone}）+ 真 Redis（匹配 ZSET 队列）。</li>
 * </ul>
 *
 * <h2>它验收什么</h2>
 * <ol>
 *   <li><b>P1 取消幂等</b>：同一玩家连续两次 {@code 2_6} 都成功，Redis 队列为空，且收到
 *       {@code 2_104 CANCELLED}；</li>
 *   <li><b>P1 匹配器进程重启不丢状态</b>：两人入队后队列在 Redis；强杀 {@code match-a} 并原节点原端口
 *       重启，第三人仍能凑齐（{@code position=0}）；三台游戏服收到同一 {@code match.found} → 各自幂等
 *       {@code room.create} → 拿到<b>同一个 {@code roomId} 与同一路由</b>（{@code 2_103}）；</li>
 *   <li><b>P2 三端完成一局</b>：三台游戏服各自 {@code room.enter} 进同一跨服房（0/1/2 号座），
 *       三人 {@code room.ready} 开局，自动叫分/出牌/过牌（走真实 {@code room.gameCommand} 与通道 C
 *       的 {@code 3_100/3_101/3_102} 推送），最终三方都收到同一份 {@code 2_101} 结算（净和为零）；</li>
 *   <li><b>P2 重连恢复</b>：对局中重复 {@code room.enter}（重连）回原座位，并重放一份 {@code 2_100}
 *       全量状态（含自己的手牌与阶段）；</li>
 *   <li><b>P2 强制切主 Fence 与新实例接管</b>：{@code SwitchoverShard(force=true)} 把 {@code room} 组切给
 *       {@code room-b}；原主 {@code room-a} 收到 FENCE 日志、不再服务（直连回 {@code NO_ROUTE}）、
 *       向在座玩家推 {@code 2_102}；三台游戏服的陈旧路由打到旧主时拿到 {@code NOT_OWNER} 并触发
 *       {@code crossserver.router.not_owner} 刷新；刷新后再进老房在新主上回 {@code ROOM_NOT_FOUND}
 *       （房间内存态不跨主迁移）；随后三服再匹配一次，在<b>新主（新代次）</b>上建出新桌并可进座。</li>
 * </ol>
 *
 * <h2>运行前提</h2>
 * 不随默认全量回归执行（根 POM Surefire 排除）；显式运行需要真 Redis（{@code -Dtest.redis.host} /
 * {@code -Dtest.redis.port}），缺参数直接失败、不跳过；真库配置由默认的
 * {@code -Dwarzone.db.properties} 提供（缺配置直接失败，不假绿）。
 */
public class ThreeGameServerMatchE2ETest {

    private static final long READY_TIMEOUT_MS = 60_000L;

    private static final long STEP_TIMEOUT_MS = 30_000L;

    private static final long GAME_TIMEOUT_MS = 120_000L;

    private static final long FENCE_TIMEOUT_MS = 60_000L;

    private static final int[] ZONES = {1, 2, 3};

    private static final long[] USERS = {1001L, 1002L, 1003L};

    private static DataSource dataSource;

    private final List<String> purposes = new CopyOnWriteArrayList<>();

    private final List<String> nodeIds = new CopyOnWriteArrayList<>();

    private final List<ChildProcess> children = new CopyOnWriteArrayList<>();

    @BeforeClass
    public static void openDatabase() throws SQLException {
        dataSource = CrossServerDbTestSupport.open();
    }

    @After
    public void cleanUp() throws SQLException {
        for (ChildProcess child : children) {
            try {
                child.close();
            } catch (RuntimeException ignored) {
                // 清理不掩盖主流程结果
            }
        }
        children.clear();
        CrossServerDbTestSupport.cleanUp(dataSource, purposes, nodeIds);
        purposes.clear();
        nodeIds.clear();
    }

    @Test
    public void threeGameServersMatchOneGameSwitchoverAndReconnect() throws Exception {
        String redis = requireRedis();
        String[] redisTarget = redis.split(":");
        purposes.addAll(List.of(RoomCalls.PURPOSE, MatchCalls.PURPOSE));
        CrossServerDbTestSupport.cleanUp(dataSource, List.of(RoomCalls.PURPOSE, MatchCalls.PURPOSE), List.of());

        String roomA = CrossServerDbTestSupport.newNodeId("flow-room-a");
        String roomB = CrossServerDbTestSupport.newNodeId("flow-room-b");
        String matchA = CrossServerDbTestSupport.newNodeId("flow-match-a");
        nodeIds.addAll(List.of(roomA, roomB, matchA));
        int roomPortA = CrossServerDbTestSupport.freePort();
        int roomPortB = CrossServerDbTestSupport.freePort();
        int matchPortA = CrossServerDbTestSupport.freePort();
        int controlPort = CrossServerDbTestSupport.freePort();
        int[] probePorts = {CrossServerDbTestSupport.freePort(), CrossServerDbTestSupport.freePort(),
                CrossServerDbTestSupport.freePort()};

        JdbcCrossNodeStore nodes = new JdbcCrossNodeStore(dataSource);
        CrossServerDbTestSupport.Scenario roomScenario = CrossServerDbTestSupport.prepareSingleGroup(
                dataSource, nodes, RoomCalls.PURPOSE,
                new CrossServerDbTestSupport.NodeSpec(roomA, "127.0.0.1", roomPortA),
                new CrossServerDbTestSupport.NodeSpec(roomB, "127.0.0.1", roomPortB),
                CrossNodeRole.PRIMARY, CrossNodeRole.STANDBY, List.of(1, 2, 3), 1, 2, 3);
        int roomGroup = roomScenario.groupOwnedBy(roomA);
        CrossServerDbTestSupport.Scenario matchScenario = CrossServerDbTestSupport.prepareSingleGroup(
                dataSource, nodes, MatchCalls.PURPOSE,
                new CrossServerDbTestSupport.NodeSpec(matchA, "127.0.0.1", matchPortA),
                null, CrossNodeRole.PRIMARY, CrossNodeRole.STANDBY, List.of(1, 2, 3), 1, 2, 3);
        int matchGroup = matchScenario.groupOwnedBy(matchA);

        // 1) 真控制面（查询 + 控制 + 看门狗服务同一端口）。
        ChildProcess control = startControlPlane(controlPort);
        children.add(control);

        // 2) 三台真游戏服进程。
        Path routerConfig = writeRouterConfig(controlPort);
        List<ChildProcess> probes = new ArrayList<>();
        for (int i = 0; i < ZONES.length; i++) {
            ChildProcess probe = startProbe(ZONES[i], USERS[i], probePorts[i], routerConfig);
            children.add(probe);
            probes.add(probe);
        }

        // 3) 跨服宿主：room 主备 + match 主节点。
        ChildProcess roomPrimary = startHost(roomA, RoomCalls.PURPOSE, roomPortA, controlPort, "PRIMARY",
                redis, probePorts, false);
        children.add(roomPrimary);
        ChildProcess roomStandby = startHost(roomB, RoomCalls.PURPOSE, roomPortB, controlPort, "STANDBY",
                redis, probePorts, false);
        children.add(roomStandby);
        ChildProcess matchPrimary = startHost(matchA, MatchCalls.PURPOSE, matchPortA, controlPort, "PRIMARY",
                redis, probePorts, true);
        children.add(matchPrimary);
        assertEquals("room 主节点应装 1 组", 1, shardsOf(roomPrimary));
        assertEquals("room 备机此时应装 0 组", 0, shardsOf(roomStandby));
        assertEquals("match 主节点应装 1 组", 1, shardsOf(matchPrimary));

        // 4) 探针路由表对齐：room 指向 room-a，match 指向 match-a。
        long epochBefore = -1L;
        for (ChildProcess probe : probes) {
            reply(probe, "refresh", "op=refresh", STEP_TIMEOUT_MS);
            String roomRoute = reply(probe, "route", "op=route purpose=room", STEP_TIMEOUT_MS);
            assertEquals(roomA, fieldOf(roomRoute, "owner"));
            long epoch = Long.parseLong(fieldOf(roomRoute, "epoch"));
            if (epochBefore < 0) {
                epochBefore = epoch;
            } else {
                assertEquals("三台游戏服解析出的房间路由代次必须一致", epochBefore, epoch);
            }
            String matchRoute = reply(probe, "route", "op=route purpose=match", STEP_TIMEOUT_MS);
            assertEquals(matchA, fieldOf(matchRoute, "owner"));
        }

        // 5) P1：取消幂等（队列键按组隔离）。
        RedisNode redisNode = redisNode("three_flow_" + Long.toHexString(System.nanoTime()),
                redisTarget[0], Integer.parseInt(redisTarget[1]));
        RedisMatchQueueStore queueStore = new RedisMatchQueueStore(redisNode);
        String scope = "g" + matchGroup;
        String queueKey = RedisMatchQueueStore.key(scope, "doudizhu", 0);
        redisNode.del(queueKey);

        ChildProcess p0 = probes.get(0);
        ChildProcess p1 = probes.get(1);
        ChildProcess p2 = probes.get(2);
        String cancelJoin = reply(p0, "match.join", "op=match.join", STEP_TIMEOUT_MS);
        assertTrue("先入队应成功：" + cancelJoin, Boolean.parseBoolean(fieldOf(cancelJoin, "accepted")));
        assertEquals("1", fieldOf(cancelJoin, "position"));
        String cancel1 = reply(p0, "match.cancel", "op=match.cancel", STEP_TIMEOUT_MS);
        assertTrue("首次取消失败：" + cancel1, Boolean.parseBoolean(fieldOf(cancel1, "accepted")));
        String cancel2 = reply(p0, "match.cancel", "op=match.cancel", STEP_TIMEOUT_MS);
        assertTrue("重复取消必须幂等成功：" + cancel2, Boolean.parseBoolean(fieldOf(cancel2, "accepted")));
        assertTrue("取消后队列应为空（key=" + queueKey + "）",
                queueStore.snapshot(scope, "doudizhu", 0, 10).isEmpty());
        frameAfter(p0, 0, "2_104", "status=CANCELLED", STEP_TIMEOUT_MS);

        // 6) P1：两人入队 → 队列在真 Redis → 强杀并重启匹配器进程 → 第三人仍凑齐。
        String join0 = reply(p0, "match.join", "op=match.join", STEP_TIMEOUT_MS);
        assertEquals("1", fieldOf(join0, "position"));
        String join1 = reply(p1, "match.join", "op=match.join", STEP_TIMEOUT_MS);
        assertEquals("2", fieldOf(join1, "position"));
        List<StoredMatchIntent> queued = queueStore.snapshot(scope, "doudizhu", 0, 10);
        assertEquals("入队两人应在 Redis 队列里（key=" + queueKey + "）：" + queued, 2, queued.size());
        frameAfter(p0, 0, "2_104", "status=QUEUED", STEP_TIMEOUT_MS);
        frameAfter(p1, 0, "2_104", "status=QUEUED", STEP_TIMEOUT_MS);

        matchPrimary.kill();
        assertFalse("匹配器进程应已被强杀", matchPrimary.isAlive());
        assertEquals("匹配器死后队列仍在 Redis（无状态）", 2,
                queueStore.snapshot(scope, "doudizhu", 0, 10).size());

        ChildProcess matchRestarted = startHost(matchA, MatchCalls.PURPOSE, matchPortA, controlPort,
                "PRIMARY", redis, probePorts, true);
        children.add(matchRestarted);
        assertEquals("重启后的匹配器应装回 1 组", 1, shardsOf(matchRestarted));
        for (ChildProcess probe : probes) {
            reply(probe, "refresh", "op=refresh", STEP_TIMEOUT_MS);
        }

        String join2 = reply(p2, "match.join", "op=match.join", STEP_TIMEOUT_MS);
        assertTrue("第三人加入应成功：" + join2, Boolean.parseBoolean(fieldOf(join2, "accepted")));
        assertEquals("第三人应凑齐一桌（position=0）", "0", fieldOf(join2, "position"));
        assertTrue("成桌后队列应清空", queueStore.snapshot(scope, "doudizhu", 0, 10).isEmpty());

        // 三台游戏服各自收到 2_103：同一 roomId + 同一路由。
        String notice0 = frameAfter(p0, 0, "2_103", "user=" + USERS[0], STEP_TIMEOUT_MS);
        String notice1 = frameAfter(p1, 0, "2_103", "user=" + USERS[1], STEP_TIMEOUT_MS);
        String notice2 = frameAfter(p2, 0, "2_103", "user=" + USERS[2], STEP_TIMEOUT_MS);
        String roomId = fieldOf(notice0, "roomId");
        assertTrue("房号应由房间分配：" + roomId, roomId.startsWith("doudizhu-"));
        assertEquals("三台游戏服必须拿到同一个 roomId", roomId, fieldOf(notice1, "roomId"));
        assertEquals("三台游戏服必须拿到同一个 roomId", roomId, fieldOf(notice2, "roomId"));
        String route = fieldOf(notice0, "route");
        assertEquals("三台游戏服必须拿到同一路由", route, fieldOf(notice1, "route"));
        assertEquals("三台游戏服必须拿到同一路由", route, fieldOf(notice2, "route"));
        assertTrue("路由应指向 room 用途与主节点：" + route, route.contains("purpose=room")
                && route.contains("groupIndex=" + roomGroup) && route.contains("ownerNodeId=" + roomA)
                && route.contains("ownerEpoch=" + epochBefore));
        assertEquals("A", fieldOf(notice0, "linkMode"));
        assertTrue("2_103 必须带三名成员：" + fieldOf(notice0, "userIds"),
                fieldOf(notice0, "userIds").contains("1001") && fieldOf(notice0, "userIds").contains("1002")
                        && fieldOf(notice0, "userIds").contains("1003"));

        // 7) P2：三端经各自游戏服进同一跨服房（0/1/2 号座）。
        String enter0 = reply(p0, "enter roomId=" + roomId, "op=enter", STEP_TIMEOUT_MS);
        assertTrue("进房失败：" + enter0, Boolean.parseBoolean(fieldOf(enter0, "joined")));
        assertEquals("0", fieldOf(enter0, "seat"));
        assertEquals("OK", fieldOf(enter0, "resultCode"));
        assertEquals(Long.toString(epochBefore), fieldOf(enter0, "epoch"));
        String enter1 = reply(p1, "enter roomId=" + roomId, "op=enter", STEP_TIMEOUT_MS);
        assertTrue("进房失败：" + enter1, Boolean.parseBoolean(fieldOf(enter1, "joined")));
        assertEquals("1", fieldOf(enter1, "seat"));
        String enter2 = reply(p2, "enter roomId=" + roomId, "op=enter", STEP_TIMEOUT_MS);
        assertTrue("进房失败：" + enter2, Boolean.parseBoolean(fieldOf(enter2, "joined")));
        assertEquals("2", fieldOf(enter2, "seat"));
        for (ChildProcess probe : probes) {
            String state = probe.awaitMatching("三方在座的全量状态",
                    line -> line.startsWith(GameServerMatchFlowProbe.FRAME_PREFIX)
                            && line.contains(" cmd=2_100 ") && line.contains(" roomId=" + roomId + " ")
                            && line.contains("1:1002:") && line.contains("2:1003:"), STEP_TIMEOUT_MS);
            assertTrue("2_100 必须带座位表：" + state, state.contains("0:1001:"));
        }

        // 8) 准备开局：第三人准备后自动开局，逐座位发 3_100（含各自 17 张手牌）。
        String ready0 = reply(p0, "ready roomId=" + roomId, "op=ready", STEP_TIMEOUT_MS);
        assertTrue("准备失败：" + ready0, Boolean.parseBoolean(fieldOf(ready0, "accepted")));
        String ready1 = reply(p1, "ready roomId=" + roomId, "op=ready", STEP_TIMEOUT_MS);
        assertTrue("准备失败：" + ready1, Boolean.parseBoolean(fieldOf(ready1, "accepted")));
        String ready2 = reply(p2, "ready roomId=" + roomId, "op=ready", STEP_TIMEOUT_MS);
        assertTrue("准备失败：" + ready2, Boolean.parseBoolean(fieldOf(ready2, "accepted")));
        String deal0 = frameAfter(p0, 0, "3_100", "user=" + USERS[0], STEP_TIMEOUT_MS);
        String deal1 = frameAfter(p1, 0, "3_100", "user=" + USERS[1], STEP_TIMEOUT_MS);
        String deal2 = frameAfter(p2, 0, "3_100", "user=" + USERS[2], STEP_TIMEOUT_MS);
        assertEquals("0", fieldOf(deal0, "seat"));
        assertEquals("1", fieldOf(deal1, "seat"));
        assertEquals("2", fieldOf(deal2, "seat"));
        assertEquals("开局每人 17 张手牌", "17", fieldOf(deal0, "handCount"));
        assertEquals("开局每人 17 张手牌", "17", fieldOf(deal1, "handCount"));
        assertEquals("开局每人 17 张手牌", "17", fieldOf(deal2, "handCount"));

        // 9) P2：对局中重连（重复 2_1）回原座并重放全量 2_100（含手牌）。
        int reconnectFrom = p0.lineCount();
        String reconnect = reply(p0, "enter roomId=" + roomId, "op=enter", STEP_TIMEOUT_MS);
        assertTrue("重连进房失败：" + reconnect, Boolean.parseBoolean(fieldOf(reconnect, "joined")));
        assertEquals("重连必须回原座位", "0", fieldOf(reconnect, "seat"));
        assertEquals("OK", fieldOf(reconnect, "resultCode"));
        String replay = frameAfter(p0, reconnectFrom, "2_100", "user=" + USERS[0], STEP_TIMEOUT_MS);
        assertEquals(roomId, fieldOf(replay, "roomId"));
        assertEquals("PLAYING", fieldOf(replay, "phase"));
        assertEquals("0", fieldOf(replay, "gameViewSeat"));
        assertEquals("17", fieldOf(replay, "gameViewHandCount"));

        // 10) P2：三端自动打完一局（叫分/出牌/过牌都走真实 room.gameCommand）。
        for (ChildProcess probe : probes) {
            reply(probe, "auto on=true", "op=auto", STEP_TIMEOUT_MS);
        }
        String settle0 = frameAfter(p0, 0, "2_101", "user=" + USERS[0], GAME_TIMEOUT_MS);
        String settle1 = frameAfter(p1, 0, "2_101", "user=" + USERS[1], GAME_TIMEOUT_MS);
        String settle2 = frameAfter(p2, 0, "2_101", "user=" + USERS[2], GAME_TIMEOUT_MS);
        assertEquals(roomId, fieldOf(settle0, "roomId"));
        assertEquals("1", fieldOf(settle0, "round"));
        assertEquals("1", fieldOf(settle1, "round"));
        assertEquals("1", fieldOf(settle2, "round"));
        String winnerSeat = fieldOf(settle0, "winnerSeat");
        assertTrue("胜者座位必须在 0..2：" + winnerSeat,
                winnerSeat.equals("0") || winnerSeat.equals("1") || winnerSeat.equals("2"));
        assertEquals("三端必须收到同一份结算", winnerSeat, fieldOf(settle1, "winnerSeat"));
        assertEquals("三端必须收到同一份结算", winnerSeat, fieldOf(settle2, "winnerSeat"));
        String deltas = fieldOf(settle0, "deltas");
        assertEquals("三端必须收到同一份结算", deltas, fieldOf(settle1, "deltas"));
        assertEquals("三端必须收到同一份结算", deltas, fieldOf(settle2, "deltas"));
        assertEquals("结算应有三个座位分数", 3, deltas.split(",").length);
        long net = 0L;
        for (String part : deltas.split(",")) {
            net += Long.parseLong(part.split(":")[1]);
        }
        assertEquals("结算净和必须为零：" + deltas, 0L, net);
        for (ChildProcess probe : probes) {
            assertTrue("自动对局不应产生游戏错误帧：" + lastErrorLine(probe),
                    probe.lines().stream().noneMatch(line -> line.startsWith(GameServerMatchFlowProbe.FRAME_PREFIX)
                            && line.contains(" cmd=3_200 ")));
            assertTrue("必须有出牌/过牌推送", probe.lines().stream().anyMatch(
                    line -> line.startsWith(GameServerMatchFlowProbe.FRAME_PREFIX)
                            && line.contains(" cmd=3_102 ")));
        }
        assertTrue("房间指标应可见：room.created", roomPrimary.outputContains("crossserver.room.created"));
        assertTrue("房间指标应可见：game.started", roomPrimary.outputContains("crossserver.game.started"));
        assertTrue("房间指标应可见：game.settled", roomPrimary.outputContains("crossserver.game.settled"));

        // 11) P2：强制切主（force=true）：租约直接换代并把组交给 room-b。
        JdbcShardLeaseStore leases = new JdbcShardLeaseStore(dataSource);
        assertEquals("切主前租约代次应与路由一致", epochBefore, leaseEpochOf(leases, roomA, roomGroup));
        int[] fenceMarks = {p0.lineCount(), p1.lineCount(), p2.lineCount()};
        long epochAfter;
        try (PlacementControlClient controlClient = CrossServerDbTestSupport.control("127.0.0.1", controlPort)) {
            PlacementControlClient.SwitchoverResult switched = controlClient.switchover(
                    new ShardKey(RoomCalls.PURPOSE, roomScenario.snapshotVersion(), roomGroup), epochBefore,
                    roomB, "e2e", "三服验收强制切主", true);
            assertTrue("强制切主必须被接受：" + switched.message(), switched.accepted());
            assertEquals("强制切主后归属应为备机", roomB, switched.ownerNodeId());
            assertTrue("强制切主代次必须推进：" + switched.ownerEpoch(), switched.ownerEpoch() > epochBefore);
            epochAfter = switched.ownerEpoch();
        }
        assertTrue("强制切主应推进一版代次", epochAfter > epochBefore);

        // 原主收到 FENCE、停止服务（直连回 NO_ROUTE），并向在座玩家推 2_102。
        roomPrimary.awaitMatching("原主收到租约 FENCE",
                line -> line.contains("crossserver.lease.fenced") || line.contains("cross.lease.fenced"),
                FENCE_TIMEOUT_MS);
        assertTrue("原主进程仍应活着（只是不再服务这一组）", roomPrimary.isAlive());
        try (CrossServerClient stale = CrossServerClient.connect("127.0.0.1", roomPortA, 5_000L)) {
            byte[] payload = new RoomEnterCodec().encodeRequest(new Object[] {new RoomEnterRequest(
                    "stale:" + USERS[0], USERS[0], ZONES[0], roomId, epochBefore)});
            CrossServerClient.Reply reply = stale.call(RoomCalls.PURPOSE, roomScenario.snapshotVersion(),
                    roomGroup, ZONES[0], RoomCalls.OPERATION_ENTER, payload);
            assertFalse("原主被 Fence 后不得再服务：" + reply.status() + " / " + reply.message(), reply.ok());
            assertEquals("原主应回 NOT_OWNER（客户端映射为 NO_ROUTE）", CrossServerClient.Status.NO_ROUTE,
                    reply.status());
        }
        for (int i = 0; i < probes.size(); i++) {
            String dismissed = frameAfter(probes.get(i), fenceMarks[i], "2_102", "roomId=" + roomId,
                    STEP_TIMEOUT_MS);
            assertEquals(roomId, fieldOf(dismissed, "roomId"));
        }
        roomStandby.awaitMatching("备机装载房间组（新代次）",
                line -> line.contains("event=crossserver.shard.loaded") && line.contains("ownerEpoch=" + epochAfter),
                FENCE_TIMEOUT_MS);

        // 12) P2：三台游戏服的陈旧路由打到旧主 → NOT_OWNER + 网关 not_owner 刷新 → 新主接管。
        for (ChildProcess probe : probes) {
            int from = probe.lineCount();
            String staleEnter = reply(probe, "enter roomId=" + roomId, "op=enter", STEP_TIMEOUT_MS);
            assertFalse("陈旧路由不得进房成功：" + staleEnter, Boolean.parseBoolean(fieldOf(staleEnter, "joined")));
            assertTrue("旧主必须回 NOT_OWNER：" + staleEnter,
                    staleEnter.contains("resultCode=NOT_OWNER") || staleEnter.contains("reason=NOT_OWNER"));
            probe.awaitMatchingAfter(from, "网关记录 crossserver.router.not_owner",
                    line -> line.startsWith(GameServerMatchFlowProbe.LOG_PREFIX)
                            && line.contains("event=crossserver.router.not_owner"), STEP_TIMEOUT_MS);
            String roomRoute = reply(probe, "route", "op=route purpose=room", STEP_TIMEOUT_MS);
            assertEquals("刷新后房间路由应指向新主", roomB, fieldOf(roomRoute, "owner"));
            assertEquals("刷新后房间路由代次应为新代次", Long.toString(epochAfter), fieldOf(roomRoute, "epoch"));
        }
        String oldRoomOnNewOwner = reply(p1, "enter roomId=" + roomId, "op=enter", STEP_TIMEOUT_MS);
        assertFalse("老房不随主迁移（新主无此房）：" + oldRoomOnNewOwner,
                Boolean.parseBoolean(fieldOf(oldRoomOnNewOwner, "joined")));
        assertEquals("新主对老房应回 ROOM_NOT_FOUND", "ROOM_NOT_FOUND", fieldOf(oldRoomOnNewOwner, "resultCode"));
        assertEquals(Long.toString(epochAfter), fieldOf(oldRoomOnNewOwner, "epoch"));

        // 13) P2 新实例接管：三服再匹配一次，新桌建在新主（新代次）上并可进座。
        int[] secondMarks = {p0.lineCount(), p1.lineCount(), p2.lineCount()};
        String rejoined0 = reply(p0, "match.join", "op=match.join", STEP_TIMEOUT_MS);
        assertTrue("重新匹配应成功：" + rejoined0, Boolean.parseBoolean(fieldOf(rejoined0, "accepted")));
        String rejoined1 = reply(p1, "match.join", "op=match.join", STEP_TIMEOUT_MS);
        assertTrue("重新匹配应成功：" + rejoined1, Boolean.parseBoolean(fieldOf(rejoined1, "accepted")));
        String rejoined2 = reply(p2, "match.join", "op=match.join", STEP_TIMEOUT_MS);
        assertTrue("重新匹配应成功：" + rejoined2, Boolean.parseBoolean(fieldOf(rejoined2, "accepted")));
        assertEquals("第三人应凑齐一桌", "0", fieldOf(rejoined2, "position"));
        String newNotice0 = frameAfter(p0, secondMarks[0], "2_103", "user=" + USERS[0], STEP_TIMEOUT_MS);
        String newNotice1 = frameAfter(p1, secondMarks[1], "2_103", "user=" + USERS[1], STEP_TIMEOUT_MS);
        String newNotice2 = frameAfter(p2, secondMarks[2], "2_103", "user=" + USERS[2], STEP_TIMEOUT_MS);
        String newRoomId = fieldOf(newNotice0, "roomId");
        assertNotEquals("新一桌必须是新 roomId", roomId, newRoomId);
        assertEquals(newRoomId, fieldOf(newNotice1, "roomId"));
        assertEquals(newRoomId, fieldOf(newNotice2, "roomId"));
        String newRoute = fieldOf(newNotice0, "route");
        assertEquals(newRoute, fieldOf(newNotice1, "route"));
        assertEquals(newRoute, fieldOf(newNotice2, "route"));
        assertTrue("新桌路由必须指向新主与新代次：" + newRoute,
                newRoute.contains("purpose=room") && newRoute.contains("ownerNodeId=" + roomB)
                        && newRoute.contains("ownerEpoch=" + epochAfter));

        String newEnter0 = reply(p0, "enter roomId=" + newRoomId, "op=enter", STEP_TIMEOUT_MS);
        assertTrue("新主进房失败：" + newEnter0, Boolean.parseBoolean(fieldOf(newEnter0, "joined")));
        assertEquals("0", fieldOf(newEnter0, "seat"));
        assertEquals(Long.toString(epochAfter), fieldOf(newEnter0, "epoch"));
        String newEnter1 = reply(p1, "enter roomId=" + newRoomId, "op=enter", STEP_TIMEOUT_MS);
        assertTrue("新主进房失败：" + newEnter1, Boolean.parseBoolean(fieldOf(newEnter1, "joined")));
        assertEquals("1", fieldOf(newEnter1, "seat"));
        String newEnter2 = reply(p2, "enter roomId=" + newRoomId, "op=enter", STEP_TIMEOUT_MS);
        assertTrue("新主进房失败：" + newEnter2, Boolean.parseBoolean(fieldOf(newEnter2, "joined")));
        assertEquals("2", fieldOf(newEnter2, "seat"));
        for (ChildProcess probe : probes) {
            probe.awaitMatching("新主下发的全量状态",
                    line -> line.startsWith(GameServerMatchFlowProbe.FRAME_PREFIX)
                            && line.contains(" cmd=2_100 ") && line.contains(" roomId=" + newRoomId + " ")
                            && line.contains("2:1003:"), STEP_TIMEOUT_MS);
        }
    }

    // ------------------------------------------------------------------ 子进程启动

    private ChildProcess startControlPlane(int grpcPort) throws Exception {
        Path dir = Path.of("target", "three-flow", "control-" + grpcPort);
        Files.createDirectories(dir);
        Properties database = databaseProperties();
        Path config = dir.resolve("publish.properties");
        String text = "purpose=" + RoomCalls.PURPOSE + '\n'
                + "zone=UTC\n"
                + "periodDays=7\n"
                + "leadTimeMs=3600000\n"
                + "prepareByMs=600000\n"
                + "tickIntervalMs=600000\n"
                + "grpcPort=" + grpcPort + '\n'
                + "placement=true\n"
                + "leaseTtlMs=15000\n"
                + "failoverGraceMs=10000\n"
                + "watchdogIntervalMs=3000\n"
                + "url=" + database.getProperty("url") + '\n'
                + "user=" + database.getProperty("user") + '\n'
                + "password=" + database.getProperty("password", "") + '\n'
                + "driver=" + database.getProperty("driver", "") + '\n'
                + "directory.url=" + database.getProperty("url") + '\n';
        Files.writeString(config, text, StandardCharsets.UTF_8);
        Path argFile = ChildProcess.writeArgFile(dir.resolve("control.args"), null,
                com.zyd.game.rpc.warzone.publish.WarZonePublishProcess.class.getName(),
                List.of("--config=" + config.toAbsolutePath(), "--seconds=600"));
        return ChildProcess.start(argFile, ChildProcess.CONTROL_PLANE_READY, READY_TIMEOUT_MS);
    }

    private Path writeRouterConfig(int controlPort) throws Exception {
        Path file = Path.of("target", "three-flow", "router.properties");
        Files.createDirectories(file.getParent());
        // 刷新间隔故意放大：切主后要保持「陈旧路由」来验证 NOT_OWNER 触发刷新这条生产路径。
        Files.writeString(file, String.join("\n",
                "control.host=127.0.0.1",
                "control.port=" + controlPort,
                "purposes=" + RoomCalls.PURPOSE + "," + MatchCalls.PURPOSE,
                "deadlineMs=5000",
                "refreshIntervalMs=60000",
                ""), StandardCharsets.UTF_8);
        return file;
    }

    private ChildProcess startProbe(int zone, long user, int peerPort, Path routerConfig) throws Exception {
        Path dir = Path.of("target", "three-flow", "gs-" + zone + "-" + peerPort);
        Files.createDirectories(dir);
        Path argFile = ChildProcess.writeArgFileWithExtra(dir.resolve("probe.args"), null,
                List.of("-D" + CrossServerRouterGatewayConfig.CONFIG_PATH_PROPERTY + "="
                        + routerConfig.toAbsolutePath().toString().replace('\\', '/')),
                GameServerMatchFlowProbe.class.getName(),
                List.of("--zone=" + zone, "--user=" + user, "--peerPort=" + peerPort,
                        "--proto=" + repoProtoDir()));
        return ChildProcess.start(argFile, GameServerMatchFlowProbe.READY_PREFIX, READY_TIMEOUT_MS);
    }

    private ChildProcess startHost(String nodeId, String purpose, int port, int controlPort, String role,
                                   String redis, int[] probePorts, boolean needsRedis) throws Exception {
        Path dir = Path.of("target", "three-flow", nodeId + "-" + port);
        Files.createDirectories(dir);
        List<String> lines = new ArrayList<>();
        lines.add("nodeId=" + nodeId);
        lines.add("purposes=" + purpose);
        lines.add("listenPort=" + port);
        lines.add("advertiseHost=127.0.0.1");
        lines.add("control.host=127.0.0.1");
        lines.add("control.port=" + controlPort);
        lines.add("nodePools=default");
        lines.add("role=" + role);
        lines.add("deadlineMs=5000");
        lines.add("leaseTtlMs=15000");
        lines.add("renewIntervalMs=2000");
        lines.add("fenceLeadMs=3000");
        for (int i = 0; i < ZONES.length; i++) {
            lines.add("gameServer.zone." + ZONES[i] + "=127.0.0.1:" + probePorts[i]);
        }
        if (needsRedis) {
            String[] target = redis.split(":");
            lines.add("matchQueue.redis.host=" + target[0]);
            lines.add("matchQueue.redis.port=" + target[1]);
            lines.add("matchQueue.redis.db=0");
        }
        lines.add("");
        Path config = dir.resolve("crossserver.properties");
        Files.writeString(config, String.join("\n", lines), StandardCharsets.UTF_8);
        // TestFeatureModule 在测试 classpath 的 services 文件里且必须给 -D purpose；给占位值让它被过滤。
        Path argFile = ChildProcess.writeArgFileWithExtra(dir.resolve("child.args"), "flow-aux-unused",
                List.of("-D" + CrossServerBootstrap.PROP_PROTO_DIR + "="
                        + repoProtoDir().toString().replace('\\', '/')),
                CrossServerBootstrap.class.getName(),
                List.of("--config=" + config.toAbsolutePath(), "--seconds=600"));
        return ChildProcess.start(argFile, ChildProcess.CROSS_SERVER_READY, READY_TIMEOUT_MS);
    }

    private int shardsOf(ChildProcess child) throws Exception {
        String ready = child.awaitLine(ChildProcess.CROSS_SERVER_READY, 1_000L);
        return child.intField(ready, "shards=");
    }

    private static Path repoProtoDir() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && dir != null; depth++) {
            for (Path candidate : List.of(dir.resolve("proto"), dir.resolve("game-platform").resolve("proto"))) {
                if (Files.isDirectory(candidate)) {
                    return candidate;
                }
            }
            dir = dir.getParent();
        }
        throw new AssertionError("找不到 proto 目录（从 " + System.getProperty("user.dir") + " 向上找）");
    }

    private static Properties databaseProperties() throws Exception {
        Properties properties = CrossServerDbTestSupport.rawProperties();
        properties.setProperty("url", CrossServerDbTestSupport.withDatabase(
                properties.getProperty("url"), CrossServerDbTestSupport.WARZONE_DATABASE));
        return properties;
    }

    private static String requireRedis() {
        String host = System.getProperty("test.redis.host");
        String port = System.getProperty("test.redis.port");
        if (host == null || host.isBlank() || port == null || port.isBlank()) {
            throw new IllegalStateException("缺少 -Dtest.redis.host / -Dtest.redis.port；"
                    + "三服真多进程验收不随默认全量执行，需显式运行：node scripts/run-mvn-quiet.mjs "
                    + "-pl crossserver -am -Dsurefire.failIfNoSpecifiedTests=false "
                    + "-Dtest=ThreeGameServerMatchE2ETest "
                    + "-Dtest.redis.host=<host> -Dtest.redis.port=<port> test");
        }
        return host.trim() + ":" + port.trim();
    }

    private static RedisNode redisNode(String name, String host, int port) {
        RedisManager.instance().init(List.of(
                new RedisNodeSpec(name, host, port, 0, 16, 16, 2_000L, false, 2_000, 2_000)));
        return RedisManager.instance().getRedisNode(name);
    }

    private static long leaseEpochOf(JdbcShardLeaseStore leases, String nodeId, int group) {
        return leases.leasesOf(nodeId).stream()
                .filter(lease -> lease.groupIndex() == group)
                .mapToLong(lease -> lease.ownerEpoch())
                .findFirst().orElse(-1L);
    }

    // ------------------------------------------------------------------ 协议行解析

    /** 发一条 stdin 命令并等对应的 REPLY 行。 */
    private static String reply(ChildProcess probe, String command, String contains, long timeoutMs)
            throws Exception {
        int from = probe.lineCount();
        probe.send(command);
        return probe.awaitMatchingAfter(from, command + " -> " + contains,
                line -> line.startsWith(GameServerMatchFlowProbe.REPLY_PREFIX) && line.contains(contains),
                timeoutMs);
    }

    /** 等一条指定 cmd 的 FRAME 行（{@code from} 之后新出现）。 */
    private static String frameAfter(ChildProcess probe, int from, String cmd, String contains,
                                     long timeoutMs) throws Exception {
        return probe.awaitMatchingAfter(from, "FRAME cmd=" + cmd + " " + contains,
                line -> line.startsWith(GameServerMatchFlowProbe.FRAME_PREFIX)
                        && line.contains(" cmd=" + cmd + " ")
                        && (contains.isEmpty() || line.contains(contains)),
                timeoutMs);
    }

    private static String fieldOf(String line, String key) {
        String token = key + "=";
        int start = line.indexOf(token);
        if (start < 0) {
            throw new AssertionError("协议行里没有 " + key + "：" + line);
        }
        int valueStart = start + token.length();
        int end = line.indexOf(' ', valueStart);
        return end < 0 ? line.substring(valueStart) : line.substring(valueStart, end);
    }

    private static String lastErrorLine(ChildProcess probe) {
        return probe.lines().stream()
                .filter(line -> line.contains(" cmd=3_200 ") || line.contains(" cmd=2_200 "))
                .reduce((a, b) -> b).orElse("(无)");
    }
}
