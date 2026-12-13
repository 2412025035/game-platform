package com.zyd.game.gameserver.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.Test;

import com.zyd.game.misc.warzone.WarZone;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.CrossNodeStatus;
import com.zyd.game.misc.warzone.placement.GroupPlacement;
import com.zyd.game.misc.warzone.placement.NodeDirectory;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerStatus;

/**
 * 多路跨服网关：本地路由、上下文注入、失败原因、NOT_OWNER 限频刷新、刷新失败保留旧表。
 */
public class CrossServerRouterGatewayTest {

    private static final String PURPOSE = "activity_a";

    private static final long VERSION = 7L;

    private static final CrossNodeInfo CROSS_1 = new CrossNodeInfo("cross-1", CrossNodeRole.PRIMARY,
            CrossNodeStatus.UP, Set.of("default"), Set.of(PURPOSE), 1, "10.0.0.11", 9101, 3L);

    private static final CrossNodeInfo CROSS_2 = new CrossNodeInfo("cross-2", CrossNodeRole.PRIMARY,
            CrossNodeStatus.UP, Set.of("default"), Set.of(PURPOSE), 1, "10.0.0.12", 9102, 5L);

    /** 记录调用的 NodeCaller 替身。 */
    static final class FakeCaller implements CrossServerRouterGateway.NodeCaller {

        final List<String> targets = new ArrayList<>();

        final List<Map<String, String>> contexts = new ArrayList<>();

        PeerCallReply reply = new PeerCallReply(PeerStatus.OK, "", new byte[] {1, 2}, "ok", Map.of());

        @Override
        public PeerCallReply call(CrossNodeInfo node, String operation, Map<String, String> context, byte[] payload) {
            targets.add(node.nodeId());
            contexts.add(new LinkedHashMap<>(context));
            return reply;
        }
    }

    private static WarZoneSnapshot warZone() {
        return new WarZoneSnapshot(PURPOSE, "2026-W50", VERSION, 1L, 1L, 0L, -1L,
                List.of(new WarZone(new WarZoneRef(PURPOSE, "2026-W50", 0), List.of(1, 2, 3), List.of(1, 2, 3)),
                        new WarZone(new WarZoneRef(PURPOSE, "2026-W50", 1), List.of(11, 12), List.of(11, 12))),
                "digest");
    }

    private static PlacementSnapshot placement(String owner0, String owner1) {
        return new PlacementSnapshot(PURPOSE, VERSION, 1L, 1L,
                List.of(new GroupPlacement(0, owner0, 2L), new GroupPlacement(1, owner1, 4L)), "digest");
    }

    private static CrossServerRouterGatewayConfig config() {
        return new CrossServerRouterGatewayConfig("10.0.0.5", 9527, Set.of(PURPOSE), 1_000L, 30_000L,
                java.nio.file.Path.of("test.properties"));
    }

    private static CrossServerRouterGateway gateway(FakeCaller caller, PlacementSnapshot placement,
                                                    NodeDirectory directory, WarZoneSnapshot warZone) {
        return gateway(caller, placement, directory, warZone,
                com.zyd.game.gameserver.zone.config.NodeDirectory.empty(), (level, event, fields) -> { });
    }

    private static CrossServerRouterGateway gateway(FakeCaller caller, PlacementSnapshot placement,
                                                    NodeDirectory directory, WarZoneSnapshot warZone,
                                                    com.zyd.game.gameserver.zone.config.NodeDirectory staticDirectory,
                                                    com.zyd.game.base.util.LogSink logSink) {
        CrossServerRouterGateway.PlacementFeed placementFeed = new CrossServerRouterGateway.PlacementFeed() {
            @Override
            public Optional<PlacementSnapshot> latest(String purpose, long snapshotVersion) {
                return Optional.ofNullable(placement);
            }

            @Override
            public NodeDirectory directory() {
                return directory;
            }
        };
        CrossServerRouterGateway.WarZoneFeed warZoneFeed = new CrossServerRouterGateway.WarZoneFeed() {
            @Override
            public Optional<WarZoneSnapshot> latest(String purpose) {
                return Optional.ofNullable(warZone);
            }
        };
        return new CrossServerRouterGateway(config(), placementFeed, warZoneFeed, caller, logSink, staticDirectory);
    }

    @Test
    public void callShouldRouteByZoneAndInjectContext() {
        FakeCaller caller = new FakeCaller();
        CrossServerRouterGateway gateway = gateway(caller, placement("cross-1", "cross-2"),
                new NodeDirectory(List.of(CROSS_1, CROSS_2)), warZone());
        gateway.refresh();

        PeerCallReply reply = gateway.call(PURPOSE, 12, "test.op", new byte[] {9});

        assertTrue(reply.ok());
        assertEquals(List.of("cross-2"), caller.targets);
        Map<String, String> context = caller.contexts.get(0);
        assertEquals(PURPOSE, context.get(CrossServerRouterGateway.CONTEXT_PURPOSE));
        assertEquals(Long.toString(VERSION), context.get(CrossServerRouterGateway.CONTEXT_SNAPSHOT_VERSION));
        assertEquals("1", context.get(CrossServerRouterGateway.CONTEXT_GROUP_INDEX));
        assertEquals("4", context.get(CrossServerRouterGateway.CONTEXT_OWNER_EPOCH));
        assertEquals("12", context.get(CrossServerRouterGateway.CONTEXT_ZONE_ID));
    }

    @Test
    public void unknownPurposeShouldBeNotReadyAndNotCallAnything() {
        FakeCaller caller = new FakeCaller();
        CrossServerRouterGateway gateway = gateway(caller, placement("cross-1", "cross-2"),
                new NodeDirectory(List.of(CROSS_1, CROSS_2)), warZone());
        gateway.refresh();

        PeerCallReply reply = gateway.call("activity_b", 1, "test.op", new byte[0]);

        assertEquals(PeerStatus.REJECTED, reply.status());
        assertEquals(CrossServerRouterGateway.REASON_NOT_READY, reply.reason());
        assertTrue(caller.targets.isEmpty());
    }

    @Test
    public void excludedZoneShouldBeNoRoute() {
        FakeCaller caller = new FakeCaller();
        CrossServerRouterGateway gateway = gateway(caller, placement("cross-1", "cross-2"),
                new NodeDirectory(List.of(CROSS_1, CROSS_2)), warZone());
        gateway.refresh();

        PeerCallReply reply = gateway.call(PURPOSE, 99, "test.op", new byte[0]);

        assertEquals(CrossServerRouterGateway.REASON_NO_ROUTE, reply.reason());
        assertTrue("被排除的服不能重试：路由里根本没有它", caller.targets.isEmpty());
    }

    @Test
    public void unknownNodeShouldBeRejectedInsteadOfGuessingAddress() {
        FakeCaller caller = new FakeCaller();
        CrossServerRouterGateway gateway = gateway(caller, placement("cross-404", "cross-2"),
                new NodeDirectory(List.of(CROSS_1, CROSS_2)), warZone());
        gateway.refresh();

        PeerCallReply reply = gateway.call(PURPOSE, 1, "test.op", new byte[0]);

        assertEquals(CrossServerRouterGateway.REASON_UNKNOWN_NODE, reply.reason());
        assertTrue(caller.targets.isEmpty());
    }

    @Test
    public void notOwnerShouldTriggerRateLimitedRefreshAndNeverAutoRetry() {
        FakeCaller caller = new FakeCaller();
        caller.reply = new PeerCallReply(PeerStatus.REJECTED, "NOT_OWNER", new byte[0], "切走了", Map.of());
        CrossServerRouterGateway gateway = gateway(caller, placement("cross-1", "cross-2"),
                new NodeDirectory(List.of(CROSS_1, CROSS_2)), warZone());
        gateway.refresh();
        long before = gateway.refreshCount();

        gateway.call(PURPOSE, 1, "test.op", new byte[0]);
        gateway.call(PURPOSE, 1, "test.op", new byte[0]);

        assertEquals("限频：1 秒内两次 NOT_OWNER 只刷新一次", before + 1, gateway.refreshCount());
        assertEquals("绝不自动重发（可能非幂等）", 2, caller.targets.size());
    }

    @Test
    public void refreshFailureShouldKeepPreviousRoutes() {
        CrossServerRouterGateway.PlacementFeed failingAfterFirst = new CrossServerRouterGateway.PlacementFeed() {

            private int calls;

            @Override
            public Optional<PlacementSnapshot> latest(String purpose, long snapshotVersion) {
                calls++;
                if (calls > 1) {
                    throw new IllegalStateException("控制面暂时不可达");
                }
                return Optional.of(placement("cross-1", "cross-2"));
            }

            @Override
            public NodeDirectory directory() {
                return new NodeDirectory(List.of(CROSS_1, CROSS_2));
            }
        };
        FakeCaller caller = new FakeCaller();
        CrossServerRouterGateway gateway = new CrossServerRouterGateway(config(), failingAfterFirst,
                purpose -> Optional.of(warZone()), caller, (level, event, fields) -> { });

        gateway.refresh();
        gateway.refresh();

        assertEquals("只影响该用途的刷新，不能清空旧表", 1, gateway.failedRefreshCount());
        assertTrue(gateway.route(PURPOSE, 1).isPresent());
        assertTrue(gateway.call(PURPOSE, 1, "test.op", new byte[0]).ok());
    }

    @Test
    public void addressConflictBetweenStaticAndRuntimeDirectoryShouldBeLoggedAsError() {
        List<String> events = new ArrayList<>();
        com.zyd.game.gameserver.zone.config.NodeDirectory staticDirectory =
                com.zyd.game.gameserver.zone.config.NodeDirectory.of(Map.of(1,
                        new com.zyd.game.gameserver.zone.config.NodeDirectory.Node(1,
                                "10.0.0.11:6001", "10.0.0.11:9101")));
        // 运行期登记的是另一个 host：静态表没改 = 能查到节点但连不上。
        CrossNodeInfo moved = new CrossNodeInfo("1", CrossNodeRole.PRIMARY, CrossNodeStatus.UP,
                Set.of("default"), Set.of(PURPOSE), 1, "10.0.0.99", 9101, 1L);
        CrossServerRouterGateway gateway = gateway(new FakeCaller(), placement("cross-1", "cross-2"),
                new NodeDirectory(List.of(CROSS_1, CROSS_2, moved)), warZone(), staticDirectory,
                (level, event, fields) -> events.add(event));

        gateway.refresh();

        assertTrue("地址不一致必须记 ERROR 事件：" + events,
                events.contains(CrossServerRouterGateway.EVENT_NODE_ADDRESS_CONFLICT));
    }

    @Test
    public void matchingAddressShouldNotLogConflict() {
        List<String> events = new ArrayList<>();
        com.zyd.game.gameserver.zone.config.NodeDirectory staticDirectory =
                com.zyd.game.gameserver.zone.config.NodeDirectory.of(Map.of(1,
                        new com.zyd.game.gameserver.zone.config.NodeDirectory.Node(1,
                                "10.0.0.11:6001", "10.0.0.11:9101")));
        CrossNodeInfo same = new CrossNodeInfo("1", CrossNodeRole.PRIMARY, CrossNodeStatus.UP,
                Set.of("default"), Set.of(PURPOSE), 1, "10.0.0.11", 9101, 1L);
        CrossServerRouterGateway gateway = gateway(new FakeCaller(), placement("cross-1", "cross-2"),
                new NodeDirectory(List.of(CROSS_1, CROSS_2, same)), warZone(), staticDirectory,
                (level, event, fields) -> events.add(event));

        gateway.refresh();

        assertFalse("地址一致不应报冲突：" + events,
                events.contains(CrossServerRouterGateway.EVENT_NODE_ADDRESS_CONFLICT));
    }

    @Test
    public void closeShouldStopServing() {    FakeCaller caller = new FakeCaller();
        CrossServerRouterGateway gateway = gateway(caller, placement("cross-1", "cross-2"),
                new NodeDirectory(List.of(CROSS_1, CROSS_2)), warZone());
        gateway.refresh();
        gateway.close();

        PeerCallReply reply = gateway.call(PURPOSE, 1, "test.op", new byte[0]);

        assertEquals(CrossServerRouterGateway.REASON_NOT_READY, reply.reason());
        assertFalse("关闭后不再调用任何节点", caller.targets.size() > 0);
        assertSame(PeerStatus.REJECTED, reply.status());
    }
}
