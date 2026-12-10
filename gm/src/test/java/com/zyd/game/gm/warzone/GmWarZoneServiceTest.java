package com.zyd.game.gm.warzone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.zyd.game.misc.warzone.WarZone;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.CrossNodeStatus;
import com.zyd.game.misc.warzone.placement.LeaseState;
import com.zyd.game.misc.warzone.placement.PlacementPlan;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;
import com.zyd.game.misc.warzone.placement.GroupPlacement;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;

/**
 * 工作台业务逻辑：视图映射、发布参数组装、切主参数、拒绝口径。
 */
class GmWarZoneServiceTest {

    private static final String PURPOSE = "activity_a";

    private static final long VERSION = 7L;

    private static WarZoneSnapshot warZone() {
        return new WarZoneSnapshot(PURPOSE, "2026-W50", VERSION, 1L, 2L, 0L, -1L,
                List.of(new WarZone(new WarZoneRef(PURPOSE, "2026-W50", 0), List.of(1, 2), List.of(1, 2)),
                        new WarZone(new WarZoneRef(PURPOSE, "2026-W50", 1), List.of(11), List.of(11))),
                "digest");
    }

    private static PlacementSnapshot placement() {
        return new PlacementSnapshot(PURPOSE, VERSION, 2L, 1L,
                List.of(new GroupPlacement(0, "cross-1", 3L), new GroupPlacement(1, "cross-2", 1L)), "digest");
    }

    private static CrossNodeInfo node(String id) {
        return new CrossNodeInfo(id, CrossNodeRole.PRIMARY, CrossNodeStatus.UP, Set.of("default"),
                Set.of(PURPOSE), 1, "10.0.0.1", 9101, 4L);
    }

    @Test
    void versionsShouldExposeGroups() {
        FakeWarZoneControl control = new FakeWarZoneControl();
        control.snapshots = List.of(warZone());

        List<GmWarZoneViews.WarZoneVersion> versions = new GmWarZoneService(control, 10).versions(PURPOSE);

        assertEquals(1, versions.size());
        assertEquals(VERSION, versions.get(0).snapshotVersion());
        assertEquals(List.of(1, 2), versions.get(0).groups().get(0).zoneIds());
        assertEquals(1, versions.get(0).groups().get(1).groupIndex());
    }

    @Test
    void boardShouldMergePlacementNodesAndLeases() {
        FakeWarZoneControl control = new FakeWarZoneControl();
        control.placement = placement();
        control.nodes = List.of(node("cross-1"), node("cross-2"));
        control.leases = List.of(new ShardLease(PURPOSE, VERSION, 0, "cross-1", 3L, LeaseState.ACTIVE, "",
                1_800_000_000_000L));

        GmWarZoneViews.PlacementBoard board = new GmWarZoneService(control, 10).board(PURPOSE, VERSION)
                .orElseThrow();

        assertEquals(2, board.groups().size());
        assertEquals("cross-1", board.groups().get(0).ownerNodeId());
        assertEquals(2, board.nodes().size());
        assertEquals(1, board.leases().size());
        assertEquals("ACTIVE", board.leases().get(0).state());
    }

    @Test
    void boardShouldBeEmptyWhenNoPlacementPublished() {
        FakeWarZoneControl control = new FakeWarZoneControl();
        assertTrue(new GmWarZoneService(control, 10).board(PURPOSE, VERSION).isEmpty());
    }

    @Test
    void publishShouldPassOperatorRevisionForceAndBuildPlacements() {
        FakeWarZoneControl control = new FakeWarZoneControl();
        GmWarZoneRequests.PublishPlacement request = new GmWarZoneRequests.PublishPlacement(VERSION, 1L, 5L,
                true, "缩容：把第 1 组换到 cross-2", List.of(
                new GmWarZoneRequests.PublishPlacement.PlacementGroup(1, "cross-2", 2L),
                new GmWarZoneRequests.PublishPlacement.PlacementGroup(0, "cross-1", 3L)));

        GmWarZoneViews.PublishOutcome outcome = new GmWarZoneService(control, 10)
                .publish(PURPOSE, request, "gm-001");

        assertTrue(outcome.published());
        assertEquals(9L, outcome.placementVersion());
        assertEquals("gm-001", control.publishedOperator);
        assertEquals(5L, control.publishedRevision);
        assertTrue(control.publishedForce);
        assertEquals(2, control.publishedPlan.placements().size());
        assertEquals(0, control.publishedPlan.placements().get(0).groupIndex());
        assertEquals("cross-2", control.publishedPlan.placements().get(1).ownerNodeId());
        assertEquals(PlacementPlan.rebuild(PURPOSE, VERSION, request.policyVersion(),
                List.of(new GroupPlacement(0, "cross-1", 3L), new GroupPlacement(1, "cross-2", 2L)), null).digest(),
                control.publishedPlan.digest());
    }

    @Test
    void publishShouldRejectEmptyGroupsAndMissingReason() {
        GmWarZoneService service = new GmWarZoneService(new FakeWarZoneControl(), 10);
        assertThrows(IllegalArgumentException.class, () -> service.publish(PURPOSE,
                new GmWarZoneRequests.PublishPlacement(VERSION, 1L, 0L, false, "理由", List.of()), "gm-001"));
        assertThrows(IllegalArgumentException.class, () -> service.publish(PURPOSE,
                new GmWarZoneRequests.PublishPlacement(VERSION, 1L, 0L, false, " ", List.of(
                        new GmWarZoneRequests.PublishPlacement.PlacementGroup(0, "cross-1", 1L))), "gm-001"));
        assertThrows(IllegalArgumentException.class, () -> service.publish(PURPOSE,
                new GmWarZoneRequests.PublishPlacement(VERSION, 1L, 0L, false, "理由", List.of(
                        new GmWarZoneRequests.PublishPlacement.PlacementGroup(0, "cross-1", 1L))), " "));
    }

    @Test
    void switchoverShouldPassKeyEpochTargetAndForce() {
        FakeWarZoneControl control = new FakeWarZoneControl();
        GmWarZoneViews.SwitchoverOutcome outcome = new GmWarZoneService(control, 10).switchover(PURPOSE, VERSION, 1,
                new GmWarZoneRequests.Switchover(4L, "cross-2", true, "原主无响应，强切"), "gm-001");

        assertTrue(outcome.accepted());
        assertEquals("cross-2", outcome.ownerNodeId());
        assertEquals(new ShardKey(PURPOSE, VERSION, 1), control.switchKey);
        assertEquals(4L, control.switchEpoch);
        assertEquals("cross-2", control.switchTarget);
        assertEquals("gm-001", control.switchOperator);
        assertEquals("原主无响应，强切", control.switchReason);
        assertTrue(control.switchForce);
    }

    @Test
    void switchoverShouldRejectMissingTargetReasonOrEpoch() {
        GmWarZoneService service = new GmWarZoneService(new FakeWarZoneControl(), 10);
        assertThrows(IllegalArgumentException.class, () -> service.switchover(PURPOSE, VERSION, 0,
                new GmWarZoneRequests.Switchover(1L, " ", false, "理由"), "gm-001"));
        assertThrows(IllegalArgumentException.class, () -> service.switchover(PURPOSE, VERSION, 0,
                new GmWarZoneRequests.Switchover(1L, "cross-2", false, ""), "gm-001"));
        assertThrows(IllegalArgumentException.class, () -> service.switchover(PURPOSE, VERSION, 0,
                new GmWarZoneRequests.Switchover(0L, "cross-2", false, "理由"), "gm-001"));
    }

    @Test
    void nodesAndLeasesShouldMapAndValidateInputs() {
        FakeWarZoneControl control = new FakeWarZoneControl();
        control.nodes = List.of(node("cross-1"));
        control.leases = List.of(new ShardLease(PURPOSE, VERSION, 0, "cross-1", 3L, LeaseState.MIGRATING,
                "cross-2", 1_800_000_000_000L));
        GmWarZoneService service = new GmWarZoneService(control, 10);

        assertEquals("cross-1", service.nodes(null).get(0).nodeId());
        assertEquals("MIGRATING", service.leases("cross-1").get(0).state());
        assertThrows(IllegalArgumentException.class, () -> service.leases(" "));
    }

    @Test
    void historyLimitMustBePositive() {
        assertThrows(IllegalArgumentException.class, () -> new GmWarZoneService(new FakeWarZoneControl(), 0));
    }

    @Test
    void versionsShouldBeEmptyForUnknownPurpose() {
        List<GmWarZoneViews.WarZoneVersion> versions = new GmWarZoneService(new FakeWarZoneControl(), 10)
                .versions("no_such_purpose");
        assertEquals(new ArrayList<>(), versions);
    }
}
