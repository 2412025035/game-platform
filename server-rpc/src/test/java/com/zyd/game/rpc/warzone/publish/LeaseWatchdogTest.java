package com.zyd.game.rpc.warzone.publish;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.GroupPlacement;
import com.zyd.game.misc.warzone.placement.LeaseState;
import com.zyd.game.misc.warzone.placement.PlacementPlan;
import com.zyd.game.misc.warzone.placement.PlacementPolicy;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;

/**
 * 故障接管巡检的验收：宽限期、挑备顺序、无备告警、方案对齐。
 */
public class LeaseWatchdogTest {

    private static final long NOW = 1_800_000_000_000L;

    private static final long TTL = 15_000L;

    private static final long GRACE = 10_000L;

    private static final String PURPOSE = "activity_a";

    private static LeaseWatchdog watchdog(PlacementTestSupport.MemLeaseStore leases,
                                          PlacementTestSupport.MemNodeStore nodes,
                                          PlacementTestSupport.RecordingRepo repo,
                                          PlacementTestSupport.RecordingLogSink log) {
        PlacementPolicy policy = PlacementTestSupport.policy(PURPOSE, "default", "core", 0);
        PlacementTestSupport.MemPolicyStore policies = new PlacementTestSupport.MemPolicyStore(policy);
        PlacementPublisher publisher = new PlacementPublisher(repo, repo, policies, nodes, leases, TTL);
        LeaseManager manager = new LeaseManager(leases, policies, nodes, TTL);
        return new LeaseWatchdog(manager, publisher, log, new LeaseWatchdog.Config(GRACE, 16, TTL));
    }

    private static void seedPlacement(PlacementTestSupport.RecordingRepo repo, String owner, long epoch) {
        PlacementPlan plan = PlacementPlan.rebuild(PURPOSE, 1L, 1L,
                List.of(new GroupPlacement(0, owner, epoch)), null);
        repo.seed(plan.toSnapshot(1L));
    }

    @Test
    public void expiredLeaseShouldFailOverToStandbyAndRepublishPlan() {
        PlacementTestSupport.MemLeaseStore leases = new PlacementTestSupport.MemLeaseStore();
        leases.put(new ShardLease(PURPOSE, 1L, 0, "cross-1", 2L, LeaseState.ACTIVE, "", NOW - GRACE - 1));
        PlacementTestSupport.MemNodeStore nodes = new PlacementTestSupport.MemNodeStore(
                PlacementTestSupport.node("cross-1", CrossNodeRole.PRIMARY, "default", PURPOSE),
                PlacementTestSupport.node("cross-core-2", CrossNodeRole.STANDBY, "core", PURPOSE));
        PlacementTestSupport.RecordingRepo repo = new PlacementTestSupport.RecordingRepo();
        seedPlacement(repo, "cross-1", 2L);
        PlacementTestSupport.RecordingLogSink log = new PlacementTestSupport.RecordingLogSink();

        int switched = watchdog(leases, nodes, repo, log).tick(NOW);

        assertEquals(1, switched);
        ShardLease after = leases.leases.get(new ShardKey(PURPOSE, 1L, 0));
        assertEquals("备池 STANDBY 优先接管", "cross-core-2", after.ownerNodeId());
        assertEquals("接管必须推进代次（防脑裂）", 3L, after.ownerEpoch());
        assertEquals("承载方案要跟着对齐，否则新主按方案续租会被拒",
                "cross-core-2", repo.latest(PURPOSE, 1L).orElseThrow().placements().get(0).ownerNodeId());
        assertTrue("接管必须留下结构化事件：" + log.events, log.contains(LeaseWatchdog.EVENT_FAILOVER));
    }

    @Test
    public void leaseWithinGraceShouldNotFailOver() {
        PlacementTestSupport.MemLeaseStore leases = new PlacementTestSupport.MemLeaseStore();
        // 到期时刻在「现在 - 5 秒」：仍在 10 秒宽限期内（可能是 GC 抖动），不能切。
        leases.put(new ShardLease(PURPOSE, 1L, 0, "cross-1", 2L, LeaseState.ACTIVE, "", NOW - 5_000L));
        PlacementTestSupport.MemNodeStore nodes = new PlacementTestSupport.MemNodeStore(
                PlacementTestSupport.node("cross-1", CrossNodeRole.PRIMARY, "default", PURPOSE),
                PlacementTestSupport.node("cross-core-2", CrossNodeRole.STANDBY, "core", PURPOSE));
        PlacementTestSupport.RecordingRepo repo = new PlacementTestSupport.RecordingRepo();
        seedPlacement(repo, "cross-1", 2L);

        int switched = watchdog(leases, nodes, repo, new PlacementTestSupport.RecordingLogSink()).tick(NOW);

        assertEquals(0, switched);
        assertEquals("cross-1", leases.leases.get(new ShardKey(PURPOSE, 1L, 0)).ownerNodeId());
    }

    @Test
    public void noCandidateShouldBeLoudlyReportedInsteadOfSilentlyDropped() {
        PlacementTestSupport.MemLeaseStore leases = new PlacementTestSupport.MemLeaseStore();
        leases.put(new ShardLease(PURPOSE, 1L, 0, "cross-1", 2L, LeaseState.ACTIVE, "", NOW - GRACE - 1));
        PlacementTestSupport.MemNodeStore nodes = new PlacementTestSupport.MemNodeStore(
                PlacementTestSupport.node("cross-1", CrossNodeRole.PRIMARY, "default", PURPOSE));
        PlacementTestSupport.RecordingRepo repo = new PlacementTestSupport.RecordingRepo();
        seedPlacement(repo, "cross-1", 2L);
        PlacementTestSupport.RecordingLogSink log = new PlacementTestSupport.RecordingLogSink();

        int switched = watchdog(leases, nodes, repo, log).tick(NOW);

        assertEquals(0, switched);
        assertTrue("没有备节点必须告警：" + log.events, log.contains(LeaseWatchdog.EVENT_NO_CANDIDATE));
    }

    @Test
    public void standbyInMainPoolShouldBePreferredOverPrimary() {
        PlacementTestSupport.MemLeaseStore leases = new PlacementTestSupport.MemLeaseStore();
        leases.put(new ShardLease(PURPOSE, 1L, 0, "cross-1", 2L, LeaseState.ACTIVE, "", NOW - GRACE - 1));
        PlacementTestSupport.MemNodeStore nodes = new PlacementTestSupport.MemNodeStore(
                PlacementTestSupport.node("cross-1", CrossNodeRole.PRIMARY, "default", PURPOSE),
                PlacementTestSupport.node("cross-2", CrossNodeRole.PRIMARY, "default", PURPOSE),
                PlacementTestSupport.node("cross-3", CrossNodeRole.STANDBY, "default", PURPOSE));
        PlacementTestSupport.RecordingRepo repo = new PlacementTestSupport.RecordingRepo();
        seedPlacement(repo, "cross-1", 2L);

        assertEquals(1, watchdog(leases, nodes, repo, new PlacementTestSupport.RecordingLogSink()).tick(NOW));
        assertEquals("同池里先选 STANDBY，再退到 PRIMARY",
                "cross-3", leases.leases.get(new ShardKey(PURPOSE, 1L, 0)).ownerNodeId());
    }
}
