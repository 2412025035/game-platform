package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Map;

import org.junit.Test;

import com.zyd.game.misc.warzone.placement.LeaseState;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallRejectedException;

/**
 * 入站硬校验：归属、代次、版本、槽状态各一条拒绝路径。
 */
public class ShardedCrossServerRouterTest {

    private static final String PURPOSE = "activity_a";

    private static final long VERSION = 1L;

    private static final ShardKey KEY = new ShardKey(PURPOSE, VERSION, 0);

    private static ShardedCrossServerRouter router(LeaseRegistry leases, VersionSlot.State targetState,
                                                  VersionSlotTest.FakeUnit unit) {
        FeatureRuntime runtime = new FeatureRuntime(PURPOSE, FeatureLifecycleType.PERIODIC);
        VersionSlot slot = runtime.slotFor(VERSION);
        slot.registerUnit(0, unit);
        if (targetState == VersionSlot.State.ACTIVE || targetState == VersionSlot.State.DRAINING) {
            slot.activate();
        }
        if (targetState == VersionSlot.State.DRAINING) {
            slot.beginDraining();
        }
        if (targetState == VersionSlot.State.UNLOADED) {
            slot.activate();
            slot.unload();
        }
        return new ShardedCrossServerRouter(Map.of(PURPOSE, runtime), leases);
    }

    private static PeerCall call(String purpose, String version, String group, String epoch) {
        return new PeerCall("test.op", Map.of(
                ShardedCrossServerRouter.CONTEXT_PURPOSE, purpose,
                ShardedCrossServerRouter.CONTEXT_SNAPSHOT_VERSION, version,
                ShardedCrossServerRouter.CONTEXT_GROUP_INDEX, group,
                ShardedCrossServerRouter.CONTEXT_OWNER_EPOCH, epoch), new byte[0]);
    }

    private static LeaseRegistry ownedBySelf(long epoch) {
        LeaseRegistry leases = new LeaseRegistry(15_000L, 0L);
        leases.apply(new ShardLease(PURPOSE, VERSION, 0, "cross-1", epoch, LeaseState.ACTIVE, "",
                Long.MAX_VALUE));
        return leases;
    }

    @Test
    public void ownedActiveShardShouldRouteToItsUnit() {
        VersionSlotTest.FakeUnit unit = new VersionSlotTest.FakeUnit("u");
        ShardedCrossServerRouter router = router(ownedBySelf(3L), VersionSlot.State.ACTIVE, unit);

        var route = router.route(call(PURPOSE, "1", "0", "3"));

        assertEquals(0, route.shardId());
        assertSame(unit, route.attachment());
        assertEquals("3", route.context().get(ShardedCrossServerRouter.CONTEXT_OWNER_EPOCH));
    }

    @Test
    public void missingContextShouldBeInvalidArgument() {
        ShardedCrossServerRouter router = router(ownedBySelf(1L), VersionSlot.State.ACTIVE,
                new VersionSlotTest.FakeUnit("u"));
        assertRejected(router, new PeerCall("op", Map.of("group_index", "0"), new byte[0]),
                ShardedCrossServerRouter.REASON_INVALID_ARGUMENT);
    }

    @Test
    public void unknownPurposeShouldBeInvalidArgument() {
        ShardedCrossServerRouter router = router(ownedBySelf(1L), VersionSlot.State.ACTIVE,
                new VersionSlotTest.FakeUnit("u"));
        assertRejected(router, call("activity_b", "1", "0", "1"),
                ShardedCrossServerRouter.REASON_INVALID_ARGUMENT);
    }

    @Test
    public void unknownVersionShouldBeVersionMismatch() {
        ShardedCrossServerRouter router = router(ownedBySelf(1L), VersionSlot.State.ACTIVE,
                new VersionSlotTest.FakeUnit("u"));
        assertRejected(router, call(PURPOSE, "9", "0", "1"),
                ShardedCrossServerRouter.REASON_VERSION_MISMATCH);
    }

    @Test
    public void drainingSlotShouldRejectAsMigrating() {
        ShardedCrossServerRouter router = router(ownedBySelf(1L), VersionSlot.State.DRAINING,
                new VersionSlotTest.FakeUnit("u"));
        assertRejected(router, call(PURPOSE, "1", "0", "1"), ShardedCrossServerRouter.REASON_MIGRATING);
    }

    @Test
    public void unloadedSlotShouldRejectAsNotOwnerSoCallersRefreshTheirRoute() {
        ShardedCrossServerRouter router = router(ownedBySelf(1L), VersionSlot.State.UNLOADED,
                new VersionSlotTest.FakeUnit("u"));
        // 交接把最后一组切走后这一版本在本进程卸载，而调用方手里还指着本进程：
        // 只有 NOT_OWNER 会让游戏服刷新路由（VERSION_MISMATCH 只是「版本不对」，不会触发刷新）。
        assertRejected(router, call(PURPOSE, "1", "0", "1"), ShardedCrossServerRouter.REASON_NOT_OWNER);
    }

    @Test
    public void notOwnerShouldBeRejectedWithNoRouteToThisNode() {
        LeaseRegistry leases = new LeaseRegistry(15_000L, 0L);
        ShardedCrossServerRouter router = router(leases, VersionSlot.State.ACTIVE,
                new VersionSlotTest.FakeUnit("u"));
        assertRejected(router, call(PURPOSE, "1", "0", "1"), ShardedCrossServerRouter.REASON_NOT_OWNER);
    }

    @Test
    public void fencedShardShouldStopServing() {
        LeaseRegistry leases = ownedBySelf(2L);
        leases.fence(KEY);
        ShardedCrossServerRouter router = router(leases, VersionSlot.State.ACTIVE,
                new VersionSlotTest.FakeUnit("u"));
        assertRejected(router, call(PURPOSE, "1", "0", "2"), ShardedCrossServerRouter.REASON_NOT_OWNER);
    }

    @Test
    public void epochMismatchShouldBeRejectedWithLocalEpoch() {
        ShardedCrossServerRouter router = router(ownedBySelf(4L), VersionSlot.State.ACTIVE,
                new VersionSlotTest.FakeUnit("u"));
        try {
            router.route(call(PURPOSE, "1", "0", "3"));
            fail("代次不一致必须拒绝：否则旧主的迟到写会被当成合法写");
        } catch (PeerCallRejectedException expected) {
            assertEquals(ShardedCrossServerRouter.REASON_EPOCH_MISMATCH, expected.reason());
            assertEquals("4", expected.context().get(ShardedCrossServerRouter.CONTEXT_OWNER_EPOCH));
        }
    }

    @Test
    public void missingUnitShouldRejectAsNotOwner() {
        LeaseRegistry leases = ownedBySelf(1L);
        FeatureRuntime runtime = new FeatureRuntime(PURPOSE, FeatureLifecycleType.PERIODIC);
        VersionSlot slot = runtime.slotFor(VERSION);
        runtime.activate(VERSION);
        ShardedCrossServerRouter router = new ShardedCrossServerRouter(Map.of(PURPOSE, runtime), leases);
        assertRejected(router, call(PURPOSE, "1", "0", "1"), ShardedCrossServerRouter.REASON_NOT_OWNER);
        assertEquals(VersionSlot.State.ACTIVE, slot.state());
    }

    private static void assertRejected(ShardedCrossServerRouter router, PeerCall call, String reason) {
        try {
            router.route(call);
            fail("应被拒绝（" + reason + "）");
        } catch (PeerCallRejectedException expected) {
            assertEquals(reason, expected.reason());
            assertTrue("拒绝消息要能定位，实际：" + expected.getMessage(), !expected.getMessage().isBlank());
        }
    }
}
