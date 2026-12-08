package com.zyd.game.rpc.warzone.publish;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.PlacementPlan;
import com.zyd.game.misc.warzone.placement.PlacementPolicy;
import com.zyd.game.misc.warzone.placement.PlacementPublishResult;

/**
 * 承载发布的编排验收：预览用策略与节点目录、发布成功后必须对齐租约、冲突时不得动租约。
 */
public class PlacementPublisherTest {

    private static final String PURPOSE = "activity_a";

    private static final long TTL = 15_000L;

    @Test
    public void previewShouldPackAccordingToPolicyAndNodes() {
        WarZoneSnapshot snapshot = PlacementTestSupport.snapshot(PURPOSE, 20, 10);
        PlacementTestSupport.MemLeaseStore leases = new PlacementTestSupport.MemLeaseStore();
        PlacementTestSupport.MemNodeStore nodes = new PlacementTestSupport.MemNodeStore(
                PlacementTestSupport.node("cross-1", CrossNodeRole.PRIMARY, "default", PURPOSE),
                PlacementTestSupport.node("cross-2", CrossNodeRole.PRIMARY, "default", PURPOSE));
        PlacementTestSupport.MemPolicyStore policies = new PlacementTestSupport.MemPolicyStore(
                PlacementTestSupport.policy(PURPOSE, "default", "", 10));
        PlacementTestSupport.RecordingRepo repo = new PlacementTestSupport.RecordingRepo();

        PlacementPlan plan = new PlacementPublisher(repo, repo, policies, nodes, leases, TTL).preview(snapshot);

        assertEquals(2, plan.groupCount());
        assertEquals("cross-1", plan.placementOf(0).orElseThrow().ownerNodeId());
        assertEquals("每台 10 服封顶：第 2 组就要换机器", "cross-2", plan.placementOf(1).orElseThrow().ownerNodeId());
    }

    @Test
    public void previewWithoutPolicyShouldFailLoudly() {
        WarZoneSnapshot snapshot = PlacementTestSupport.snapshot(PURPOSE, 10, 10);
        PlacementTestSupport.MemLeaseStore leases = new PlacementTestSupport.MemLeaseStore();
        PlacementTestSupport.MemNodeStore nodes = new PlacementTestSupport.MemNodeStore();
        PlacementTestSupport.MemPolicyStore policies = new PlacementTestSupport.MemPolicyStore();
        PlacementTestSupport.RecordingRepo repo = new PlacementTestSupport.RecordingRepo();

        try {
            new PlacementPublisher(repo, repo, policies, nodes, leases, TTL).preview(snapshot);
            fail("没有策略必须抛：猜一份默认策略会让「还没安排」看起来像「安排好了」");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("cross_placement_policy"));
        }
    }

    @Test
    public void publishShouldAlignLeasesWhenWritten() {
        PlacementTestSupport.MemLeaseStore leases = new PlacementTestSupport.MemLeaseStore();
        PlacementTestSupport.MemNodeStore nodes = new PlacementTestSupport.MemNodeStore(
                PlacementTestSupport.node("cross-1", CrossNodeRole.PRIMARY, "default", PURPOSE));
        PlacementTestSupport.MemPolicyStore policies = new PlacementTestSupport.MemPolicyStore(
                PlacementTestSupport.policy(PURPOSE, "default", "", 0));
        PlacementTestSupport.RecordingRepo repo = new PlacementTestSupport.RecordingRepo();
        PlacementPublisher publisher = new PlacementPublisher(repo, repo, policies, nodes, leases, TTL);
        PlacementPlan plan = publisher.preview(PlacementTestSupport.snapshot(PURPOSE, 10, 10));

        PlacementPublishResult result = publisher.publish(plan, 0L, "gm-001", false);

        assertTrue(result.published());
        assertEquals("发布后必须把租约对齐，否则新节点拿不到租约", plan.placements(), leases.aligned);
    }

    @Test
    public void conflictShouldNotTouchLeases() {
        PlacementTestSupport.MemLeaseStore leases = new PlacementTestSupport.MemLeaseStore();
        PlacementTestSupport.MemNodeStore nodes = new PlacementTestSupport.MemNodeStore(
                PlacementTestSupport.node("cross-1", CrossNodeRole.PRIMARY, "default", PURPOSE));
        PlacementTestSupport.MemPolicyStore policies = new PlacementTestSupport.MemPolicyStore(
                PlacementTestSupport.policy(PURPOSE, "default", "", 0));
        PlacementTestSupport.RecordingRepo repo = new PlacementTestSupport.RecordingRepo();
        repo.override = PlacementPublishResult.conflict(7L, "修订号已变化");
        PlacementPublisher publisher = new PlacementPublisher(repo, repo, policies, nodes, leases, TTL);
        PlacementPlan plan = publisher.preview(PlacementTestSupport.snapshot(PURPOSE, 10, 10));

        PlacementPublishResult result = publisher.publish(plan, 3L, "gm-001", false);

        assertTrue(!result.published());
        assertEquals(7L, result.revision());
        assertTrue("冲突时不能动租约：" + leases.aligned, leases.aligned.isEmpty());
    }

    @Test
    public void republishShouldCarryThePreviousPlanForward() {
        PlacementTestSupport.MemLeaseStore leases = new PlacementTestSupport.MemLeaseStore();
        PlacementTestSupport.MemNodeStore nodes = new PlacementTestSupport.MemNodeStore(
                PlacementTestSupport.node("cross-1", CrossNodeRole.PRIMARY, "default", PURPOSE),
                PlacementTestSupport.node("cross-2", CrossNodeRole.PRIMARY, "default", PURPOSE));
        PlacementTestSupport.MemPolicyStore policies = new PlacementTestSupport.MemPolicyStore(
                PlacementTestSupport.policy(PURPOSE, "default", "", 0));
        PlacementTestSupport.RecordingRepo repo = new PlacementTestSupport.RecordingRepo();
        PlacementPublisher publisher = new PlacementPublisher(repo, repo, policies, nodes, leases, TTL);
        PlacementPlan plan = publisher.preview(PlacementTestSupport.snapshot(PURPOSE, 20, 10));
        publisher.publish(plan, 0L, "gm-001", false);

        Optional<PlacementPublishResult> republished = publisher.republishOwner(
                new com.zyd.game.misc.warzone.placement.ShardKey(PURPOSE, 1L, 0), "cross-2", 9L,
                "system:auto-failover");

        assertTrue(republished.isPresent());
        var latest = repo.latest(PURPOSE, 1L).orElseThrow();
        assertEquals("cross-2", latest.placements().get(0).ownerNodeId());
        assertEquals(9L, latest.placements().get(0).ownerEpoch());
        assertEquals("未被改动的组必须原样保留", 2, latest.placements().size());
        assertTrue(repo.latest(PURPOSE, 1L).orElseThrow().digestMatches());
    }
}
