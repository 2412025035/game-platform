package com.zyd.game.rpc.warzone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Set;

import org.junit.Test;

import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.CrossNodeStatus;
import com.zyd.game.misc.warzone.placement.GroupPlacement;
import com.zyd.game.misc.warzone.placement.LeaseState;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;
import com.zyd.game.misc.warzone.placement.ShardLease;

/**
 * 承载分片消息的编解码往返：字段漏搬不会报错，只会表现为「路由到错的节点」或「代次永远是 0」，
 * 所以每个字段都要逐项比对。
 */
public class PlacementCodecTest {

    @Test
    public void nodeShouldRoundTrip() {
        CrossNodeInfo node = new CrossNodeInfo("cross-core-1", CrossNodeRole.PRIMARY, CrossNodeStatus.UP,
                Set.of("core", "default"), Set.of("global_core", "activity_a"), 2, "10.0.0.5", 9101, 7L);

        CrossNodeInfo decoded = PlacementCodec.toNode(PlacementCodec.toNodeMessage(node));

        assertEquals(node, decoded);
    }

    @Test
    public void placementShouldRoundTrip() {
        PlacementSnapshot snapshot = new PlacementSnapshot("activity_a", 17L, 3L, 2L,
                List.of(new GroupPlacement(0, "cross-1", 1L), new GroupPlacement(1, "cross-2", 4L)),
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");

        var decoded = PlacementCodec.toPlacements(PlacementCodec.toPlacementMessage(snapshot));

        assertEquals(snapshot.placements(), decoded);
    }

    @Test
    public void leaseShouldRoundTripIncludingMigratingState() {
        ShardLease lease = new ShardLease("activity_a", 17L, 5, "cross-1", 9L, LeaseState.MIGRATING,
                "cross-2", 1_700_000_000_000L);

        ShardLease decoded = PlacementCodec.toLease(PlacementCodec.toLeaseMessage(lease));

        assertEquals(lease, decoded);
        assertEquals(LeaseState.MIGRATING, decoded.state());
        assertTrue(decoded.heldBy("cross-1", 9L));
    }
}
