package com.zyd.game.gameserver.peer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.gameserver.zone.config.NodeDirectory;
import com.zyd.game.gameserver.zone.config.ZoneConfig;
import com.zyd.game.gameserver.zone.config.ZoneMergeRecord;
import com.zyd.game.gameserver.zone.config.ZoneResourceConfig;
import com.zyd.game.gameserver.zone.config.ZoneTopologySnapshot;
import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;
import com.zyd.game.gameserver.zone.placement.PlacementSnapshot;
import com.zyd.game.gameserver.zone.placement.PlacementState;
import com.zyd.game.gameserver.zone.placement.PlacementStats;
import com.zyd.game.gameserver.zone.placement.UnitPlacement;

/**
 * {@link ZoneUserCallRouter} 的四条口径：
 * <b>活区 / 合服老区都能推出目标节点；本机不绕网络；节点信息缺失要显式报原因</b>。
 *
 * <h2>为什么这些区分决定运维动作</h2>
 * <ul>
 *   <li>{@code UNKNOWN_LOCATION} —— 连「属于哪个单元」都不知道（区号没登记）：补区服配置；</li>
 *   <li>{@code NO_ROUTE} —— 知道单元但 {@code NodeId} 没回填 / {@code nodeconfig} 缺地址：补库；</li>
 *   <li>返回空列表 —— 目标就在本进程：本地优先已经试过，不能再自己调自己；</li>
 *   <li>返回一台 —— 唯一正确的跨进程目标。</li>
 * </ul>
 * 把它们合并成「问所有候选」会把「配置漏了」伪装成「用户不在线」，GM 只会反复重发。
 *
 * <h2>敏感性（1:1）</h2>
 * ① 不查 {@code nodeconfig}（直接给一个固定地址）→ {@link #resolvesAliveZoneToItsNodePeer()} 红；
 * ② {@code unitIdOfUserAnywhere} 跳过合服重定向 → {@link #resolvesMergedAwayZoneThroughRedirect()} 红。
 */
public class ZoneUserCallRouterTest {

    private static final long T0 = 1_700_000_000_000L;

    private static final NodeDirectory TWO_NODES = NodeDirectory.of(Map.of(
            Integer.valueOf(1), new NodeDirectory.Node(1, "127.0.0.1:60431", "10.0.0.1:9600"),
            Integer.valueOf(2), new NodeDirectory.Node(2, "127.0.0.1:60432", "10.0.0.2:9600")));

    private static ZoneConfig zoneIn(int zoneId, int unitId, int nodeId) {
        ZoneResourceConfig unit = new ZoneResourceConfig(unitId, "zone_db_" + unitId, "cache_redis1", null, nodeId);
        ZoneConfig zone = new ZoneConfig(zoneId, "s" + zoneId, 0, unitId, new Date(T0), true, false,
                0, 1000, 5000, new Date(0L), new Date(4_000_000_000_000L),
                new Date(0L), new Date(4_000_000_000_000L),
                "", "", new Date(T0), Collections.<String>emptySet(), 0);
        unit.addZoneConfig(zone);
        return zone;
    }

    private static ZoneTopologySnapshot snapshot(NodeDirectory directory,
                                                 Map<Integer, Integer> zoneToUnit,
                                                 Map<Integer, Integer> unitToNode,
                                                 ZoneMergeRecord... records) {
        return ZoneTopologySnapshot.of(
                Collections.singletonList(zoneIn(7, 70, 2)),
                records == null ? null : Arrays.asList(records),
                null, directory, zoneToUnit, unitToNode);
    }

    private static ZoneTopologySnapshot plainSnapshot() {
        return snapshot(TWO_NODES,
                Map.of(Integer.valueOf(7), Integer.valueOf(70)),
                Map.of(Integer.valueOf(70), Integer.valueOf(2)));
    }

    private static ZoneMergeRecord mergedAway() {
        return new ZoneMergeRecord("t1", new Date(T0), Arrays.asList(60), 70,
                Arrays.asList(7), Arrays.asList(1), true);
    }

    @Test
    public void resolvesAliveZoneToItsNodePeer() {
        ZoneUserCallRouter router = new ZoneUserCallRouter(() -> plainSnapshot(), 1, List.of());

        assertEquals("7 服 → 单元 70 → 节点 2 → nodeconfig 的 peerHostPort",
                List.of("10.0.0.2:9600"), router.candidates(ZoneUserIdCodec.encode(7, 123)));
    }

    @Test
    public void resolvesMergedAwayZoneThroughRedirect() {
        ZoneTopologySnapshot snapshot = snapshot(TWO_NODES,
                Map.of(Integer.valueOf(7), Integer.valueOf(70)),
                Map.of(Integer.valueOf(70), Integer.valueOf(2)),
                mergedAway());
        ZoneUserCallRouter router = new ZoneUserCallRouter(() -> snapshot, 1, List.of());

        assertEquals("老区 1 服已并入单元 70，仍要路由到节点 2（0 迁移）",
                List.of("10.0.0.2:9600"), router.candidates(ZoneUserIdCodec.encode(1, 9)));
    }

    @Test
    public void targetOnTheLocalNodeDoesNotCallItselfOverTheNetwork() {
        ZoneTopologySnapshot snapshot = snapshot(TWO_NODES,
                Map.of(Integer.valueOf(7), Integer.valueOf(70)),
                Map.of(Integer.valueOf(70), Integer.valueOf(1)));
        ZoneUserCallRouter router = new ZoneUserCallRouter(() -> snapshot, 1, List.of());

        assertEquals("目标节点就是本进程：本地优先已试过，返回空列表（只问本地）",
                List.of(), router.candidates(ZoneUserIdCodec.encode(7, 1)));
    }

    @Test
    public void nodeIdZeroIsNoRoute() {
        ZoneTopologySnapshot snapshot = snapshot(TWO_NODES,
                Map.of(Integer.valueOf(7), Integer.valueOf(70)),
                Map.of(Integer.valueOf(70), Integer.valueOf(0)));
        ZoneUserCallRouter router = new ZoneUserCallRouter(() -> snapshot, 1, List.of());

        long userId = ZoneUserIdCodec.encode(7, 1);
        try {
            router.candidates(userId);
            fail("NodeId=0 表示没回填：必须显式 NO_ROUTE，不能猜一个节点");
        } catch (UserCallRouter.NoRouteException expected) {
            assertEquals(ZoneUserCallRouter.REASON_NO_ROUTE, expected.reason());
            String message = expected.getMessage();
            assertTrue("明细要带 userId：" + message, message.contains("userId=" + userId));
            assertTrue("明细要带 originZoneId：" + message, message.contains("originZoneId=7"));
            assertTrue("明细要带 unitId：" + message, message.contains("unitId=70"));
            assertTrue("明细要带 nodeId：" + message, message.contains("nodeId=0"));
        }
    }

    @Test
    public void missingPeerHostPortIsNoRoute() {
        // 单元归节点 3，但 nodeconfig 里没有节点 3
        ZoneTopologySnapshot snapshot = snapshot(TWO_NODES,
                Map.of(Integer.valueOf(7), Integer.valueOf(70)),
                Map.of(Integer.valueOf(70), Integer.valueOf(3)));
        ZoneUserCallRouter router = new ZoneUserCallRouter(() -> snapshot, 1, List.of());

        try {
            router.candidates(ZoneUserIdCodec.encode(7, 1));
            fail("nodeconfig 里没有这个节点：必须显式 NO_ROUTE");
        } catch (UserCallRouter.NoRouteException expected) {
            assertEquals(ZoneUserCallRouter.REASON_NO_ROUTE, expected.reason());
            assertTrue("明细要带 nodeId=3，运维才知道补哪一行：" + expected.getMessage(),
                    expected.getMessage().contains("nodeId=3"));
            assertTrue("明细要点名 nodeconfig：" + expected.getMessage(),
                    expected.getMessage().contains("nodeconfig"));
        }
    }

    @Test
    public void unknownZoneFallsBackToCandidateList() {
        ZoneUserCallRouter router = new ZoneUserCallRouter(() -> plainSnapshot(), 1,
                List.of("10.0.0.9:9600"));

        assertEquals("区号没登记 = 问所有候选（不在的服会回 USER_OFFLINE），不是报不在线",
                List.of("10.0.0.9:9600"), router.candidates(ZoneUserIdCodec.encode(999, 1)));
    }

    @Test
    public void unknownZoneWithoutCandidatesIsUnknownLocation() {
        ZoneUserCallRouter router = new ZoneUserCallRouter(() -> plainSnapshot(), 1, List.of());

        long userId = ZoneUserIdCodec.encode(999, 1);
        try {
            router.candidates(userId);
            fail("不知道位置又没有候选：不能默默返回空（空 = 只问本地）");
        } catch (UserCallRouter.NoRouteException expected) {
            assertEquals(ZoneUserCallRouter.REASON_UNKNOWN_LOCATION, expected.reason());
            assertTrue("明细要带 userId：" + expected.getMessage(), expected.getMessage().contains("userId=" + userId));
        }
    }

    @Test
    public void invalidUserIdIsUnknownLocation() {
        ZoneUserCallRouter router = new ZoneUserCallRouter(() -> plainSnapshot(), 1, List.of());

        try {
            router.candidates(1L);
            fail("不是十进制区号编码的 id 不能拿去路由");
        } catch (UserCallRouter.NoRouteException expected) {
            assertEquals(ZoneUserCallRouter.REASON_UNKNOWN_LOCATION, expected.reason());
            assertTrue(expected.getMessage().contains("1"));
        }
    }

    @Test
    public void hotReloadedSnapshotTakesEffectImmediately() {
        ZoneTopologySnapshot before = plainSnapshot();
        ZoneTopologySnapshot after = snapshot(NodeDirectory.of(Map.of(
                        Integer.valueOf(1), new NodeDirectory.Node(1, "127.0.0.1:60431", "10.0.0.1:9600"),
                        Integer.valueOf(2), new NodeDirectory.Node(2, "127.0.0.1:60432", "10.0.0.2:9700"))),
                Map.of(Integer.valueOf(7), Integer.valueOf(70)),
                Map.of(Integer.valueOf(70), Integer.valueOf(2)));
        final ZoneTopologySnapshot[] current = {before};
        ZoneUserCallRouter router = new ZoneUserCallRouter(() -> current[0], 1, List.of());

        assertEquals(List.of("10.0.0.2:9600"), router.candidates(ZoneUserIdCodec.encode(7, 1)));
        current[0] = after;
        assertEquals("热更换了节点地址：下一次路由必须立刻用新值",
                List.of("10.0.0.2:9700"), router.candidates(ZoneUserIdCodec.encode(7, 1)));
    }

    private static PlacementSnapshot placementOf(int unitId, int ownerNodeId, PlacementState state) {
        return new PlacementSnapshot(1L, T0, "test",
                Map.of(Integer.valueOf(unitId),
                        new UnitPlacement(unitId, ownerNodeId, 1L, state, Long.MAX_VALUE)));
    }

    @Test
    public void placementTakesPriorityOverStaticNodeId() {
        PlacementStats stats = new PlacementStats();
        ZoneUserCallRouter router = new ZoneUserCallRouter(() -> plainSnapshot(), 1, List.of(),
                () -> placementOf(70, 1, PlacementState.ACTIVE), stats);

        assertEquals("归属快照说本机持有：即使静态 NodeId=2，也不能绕网络调自己",
                List.of(), router.candidates(ZoneUserIdCodec.encode(7, 1)));
        assertEquals(Long.valueOf(1L), stats.snapshot().get("routedToPlacement"));
        assertEquals(Long.valueOf(0L), stats.snapshot().get("routedToStaticFallback"));
    }

    @Test
    public void placementDrainingRoutesToCurrentOwner() {
        PlacementStats stats = new PlacementStats();
        ZoneUserCallRouter router = new ZoneUserCallRouter(() -> plainSnapshot(), 1, List.of(),
                () -> placementOf(70, 2, PlacementState.DRAINING), stats);

        assertEquals("排空期间旧主还在处理已到达的调用：仍路由到它",
                List.of("10.0.0.2:9600"), router.candidates(ZoneUserIdCodec.encode(7, 1)));
        assertEquals(Long.valueOf(1L), stats.snapshot().get("routedToDraining"));
    }

    @Test
    public void fencedPlacementIsNotOwnerAndDoesNotFallBackToStatic() {
        PlacementStats stats = new PlacementStats();
        ZoneUserCallRouter router = new ZoneUserCallRouter(() -> plainSnapshot(), 1, List.of(),
                () -> placementOf(70, 2, PlacementState.FENCED), stats);

        try {
            router.candidates(ZoneUserIdCodec.encode(7, 1));
            fail("FENCED 表示已失权：不能回落到静态 NodeId 把流量送回旧主");
        } catch (UserCallRouter.NoRouteException expected) {
            assertEquals(ZoneUserCallRouter.REASON_NOT_OWNER, expected.reason());
            assertTrue("明细要带 state=FENCED：" + expected.getMessage(),
                    expected.getMessage().contains("state=FENCED"));
        }
        assertEquals(Long.valueOf(1L), stats.snapshot().get("deniedNotOwner"));
        assertEquals("没有回落静态，所以静态计数必须为 0",
                Long.valueOf(0L), stats.snapshot().get("routedToStaticFallback"));
    }

    @Test
    public void unknownPlacementFallsBackToStaticNodeId() {
        PlacementStats stats = new PlacementStats();
        ZoneUserCallRouter router = new ZoneUserCallRouter(() -> plainSnapshot(), 1, List.of(),
                () -> placementOf(70, 0, PlacementState.UNKNOWN), stats);

        assertEquals("UNKNOWN = 控制面还没结论：P0 按旧口径回落，结论与接入前一致",
                List.of("10.0.0.2:9600"), router.candidates(ZoneUserIdCodec.encode(7, 1)));
        assertEquals(Long.valueOf(1L), stats.snapshot().get("routedToStaticFallback"));
    }

    @Test
    public void missingPlacementFallsBackToStaticNodeId() {
        PlacementStats stats = new PlacementStats();
        ZoneUserCallRouter router = new ZoneUserCallRouter(() -> plainSnapshot(), 1, List.of(),
                () -> PlacementSnapshot.empty("test", T0), stats);

        assertEquals("没有该单元的快照记录：走旧的 ZoneResource.NodeId 口径",
                List.of("10.0.0.2:9600"), router.candidates(ZoneUserIdCodec.encode(7, 1)));
        assertEquals(Long.valueOf(1L), stats.snapshot().get("routedToStaticFallback"));
    }

    @Test
    public void placementOwnerWithoutPeerIsNoRoute() {
        ZoneUserCallRouter router = new ZoneUserCallRouter(() -> plainSnapshot(), 1, List.of(),
                () -> placementOf(70, 3, PlacementState.ACTIVE), null);

        try {
            router.candidates(ZoneUserIdCodec.encode(7, 1));
            fail("归属快照给了节点 3，但 nodeconfig 没有它的地址：必须显式 NO_ROUTE");
        } catch (UserCallRouter.NoRouteException expected) {
            assertEquals(ZoneUserCallRouter.REASON_NO_ROUTE, expected.reason());
            assertTrue("明细要说明走的是 placement：" + expected.getMessage(),
                    expected.getMessage().contains("via=placement"));
        }
    }
}
