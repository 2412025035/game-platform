package com.zyd.game.misc.warzone.placement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.misc.Fixtures;
import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.RemainderPolicy;
import com.zyd.game.misc.warzone.WarZonePartitionCalculator;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.zone.ZoneDefinition;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneStatus;

/**
 * 物理承载分片计算的验收：自动铺排、显式指定、拆组拒绝、容量与代次。
 *
 * <p>用例只吃纯计算输入，不连库、不起进程、不读墙上时钟。
 */
public class ShardPlacementCalculatorTest {

    private static final long T0 = 1_000L * Fixtures.DAY;

    // ------------------------------------------------------------------ 夹具

    private static ZoneDirectorySnapshot zones(int count) {
        List<ZoneDefinition> list = new ArrayList<>(count);
        for (int zoneId = 1; zoneId <= count; zoneId++) {
            list.add(Fixtures.zone(zoneId, T0, ZoneStatus.OPEN, zoneId));
        }
        return Fixtures.directory(9L, T0, list.toArray(new ZoneDefinition[0]));
    }

    private static WarZoneSnapshot snapshot(String purpose, WarZoneRule rule, ZoneDirectorySnapshot directory) {
        PartitionPlan plan = WarZonePartitionCalculator.plan(rule, directory, T0 + 10 * Fixtures.DAY);
        return WarZoneSnapshot.of(plan, 1L, 0L, -1L);
    }

    private static WarZoneSnapshot groupedSnapshot(String purpose, int zoneCount, int groupSize) {
        return snapshot(purpose,
                Fixtures.grouped(purpose, "2026-W50", 1L, groupSize, 0, RemainderPolicy.REJECT),
                zones(zoneCount));
    }

    private static CrossNodeInfo node(String nodeId, CrossNodeRole role, CrossNodeStatus status, String pool,
                                      int weight, String... purposes) {
        return new CrossNodeInfo(nodeId, role, status, java.util.Set.of(pool), java.util.Set.of(purposes), weight,
                "10.0.0.1", 9000 + nodeId.hashCode() % 100, 1L);
    }

    private static CrossNodeInfo primary(String nodeId, String pool, int weight, String... purposes) {
        return node(nodeId, CrossNodeRole.PRIMARY, CrossNodeStatus.UP, pool, weight, purposes);
    }

    private static CrossNodeInfo standby(String nodeId, String pool, String... purposes) {
        return node(nodeId, CrossNodeRole.STANDBY, CrossNodeStatus.UP, pool, 1, purposes);
    }

    private static PlacementPolicy policy(String purpose, int maxZonesPerNode, List<PinOverride> pins) {
        return new PlacementPolicy(purpose, 1L, "default", "", AutoPlacementStrategy.CONTIGUOUS_PACK,
                maxZonesPerNode, 0, false, pins);
    }

    private static PlacementPolicy weightedPolicy(String purpose, int maxZonesPerNode, boolean sticky) {
        return new PlacementPolicy(purpose, 1L, "default", "", AutoPlacementStrategy.WEIGHTED_BALANCE,
                maxZonesPerNode, 0, sticky, List.of());
    }

    // ------------------------------------------------------------------ 全服唯一权威核心服

    @Test
    public void coreServerShouldPinAllGroupsToOneNode() {
        WarZoneSnapshot snapshot = snapshot("global_core",
                Fixtures.singletonGlobal("global_core", "2026-W50", 1L, false), zones(60));
        PlacementPolicy policy = new PlacementPolicy("global_core", 1L, "core", "core",
                AutoPlacementStrategy.CONTIGUOUS_PACK, 0, 0, false,
                List.of(new PinOverride.AllGroups("cross-core-1")));
        List<CrossNodeInfo> nodes = List.of(
                primary("cross-core-1", "core", 1, "global_core"),
                standby("cross-core-2", "core", "global_core"));

        PlacementPlan plan = ShardPlacementCalculator.plan(snapshot, policy, nodes, Optional.empty());

        assertEquals(1, plan.groupCount());
        assertEquals("cross-core-1", plan.placementOf(0).orElseThrow().ownerNodeId());
        assertEquals("首次承载代次为 1", 1L, plan.placementOf(0).orElseThrow().ownerEpoch());
        assertTrue("备节点不能出现在自动铺排结果里：" + plan.placements(),
                plan.placements().stream().noneMatch(p -> p.ownerNodeId().equals("cross-core-2")));
    }

    // ------------------------------------------------------------------ 活动 A / B 的自动铺排

    @Test
    public void activityAShouldPackOneHundredZonesPerNode() {
        // 200 服、每 10 服一组 → 20 组；每台最多 100 服 → g0..g9 在 cross-1，g10..g19 在 cross-2。
        WarZoneSnapshot snapshot = groupedSnapshot("activity_a", 200, 10);
        PlacementPolicy policy = policy("activity_a", 100, List.of());
        List<CrossNodeInfo> nodes = List.of(
                primary("cross-1", "default", 1, "activity_a"),
                primary("cross-2", "default", 1, "activity_a"));

        PlacementPlan plan = ShardPlacementCalculator.plan(snapshot, policy, nodes, Optional.empty());

        assertEquals(20, plan.groupCount());
        for (GroupPlacement placement : plan.placements()) {
            String expected = placement.groupIndex() < 10 ? "cross-1" : "cross-2";
            assertEquals("第 " + placement.groupIndex() + " 组", expected, placement.ownerNodeId());
        }
    }

    @Test
    public void activityBShouldPackFiftyZonesPerNodeOnTheSameNodes() {
        // 100 服、每 5 服一组 → 20 组；每台最多 50 服 → g0..g9 在 cross-1，g10..g19 在 cross-2。
        WarZoneSnapshot snapshot = groupedSnapshot("activity_b", 100, 5);
        PlacementPolicy policy = policy("activity_b", 50, List.of());
        List<CrossNodeInfo> nodes = List.of(
                primary("cross-1", "default", 1, "activity_a", "activity_b"),
                primary("cross-2", "default", 1, "activity_a", "activity_b"));

        PlacementPlan plan = ShardPlacementCalculator.plan(snapshot, policy, nodes, Optional.empty());

        assertEquals(20, plan.groupCount());
        assertEquals("cross-1", plan.placementOf(0).orElseThrow().ownerNodeId());
        assertEquals("cross-1", plan.placementOf(9).orElseThrow().ownerNodeId());
        assertEquals("cross-2", plan.placementOf(10).orElseThrow().ownerNodeId());
        assertEquals("cross-2", plan.placementOf(19).orElseThrow().ownerNodeId());
    }

    // ------------------------------------------------------------------ 显式指定与拒绝

    @Test
    public void zoneRangeThatSplitsAGroupShouldBeRejected() {
        // 100 服、每 10 服一组；区间 1~55 会把第 5 组（51~60）切两半。
        WarZoneSnapshot snapshot = groupedSnapshot("activity_a", 100, 10);
        PlacementPolicy policy = policy("activity_a", 0,
                List.of(new PinOverride.ZoneRange(1, 55, "cross-1")));
        List<CrossNodeInfo> nodes = List.of(
                primary("cross-1", "default", 1, "activity_a"),
                primary("cross-2", "default", 1, "activity_a"));

        try {
            ShardPlacementCalculator.plan(snapshot, policy, nodes, Optional.empty());
            fail("区间把逻辑战区切两半必须拒绝");
        } catch (PlacementException expected) {
            assertTrue(expected.has(PlacementCode.GROUP_PLACEMENT_SPLIT));
            assertTrue("消息要指名组号与越界 zoneId，实际：" + expected.getMessage(),
                    expected.getMessage().contains("第 5 组")
                            && expected.getMessage().contains("56"));
        }
    }

    @Test
    public void zoneRangeAlignedWithGroupsShouldPinThem() {
        // 区间 1~50 恰好覆盖 g0..g4，可正常指定。
        WarZoneSnapshot snapshot = groupedSnapshot("activity_a", 100, 10);
        PlacementPolicy policy = policy("activity_a", 0,
                List.of(new PinOverride.ZoneRange(1, 50, "cross-vip")));
        List<CrossNodeInfo> nodes = List.of(
                primary("cross-1", "default", 1, "activity_a"),
                primary("cross-vip", "default", 1, "activity_a"));

        PlacementPlan plan = ShardPlacementCalculator.plan(snapshot, policy, nodes, Optional.empty());

        for (int groupIndex = 0; groupIndex < 5; groupIndex++) {
            assertEquals("cross-vip", plan.placementOf(groupIndex).orElseThrow().ownerNodeId());
        }
        assertNotEquals("cross-vip", plan.placementOf(5).orElseThrow().ownerNodeId());
    }

    @Test
    public void pinToNodeWithoutPurposeCapabilityShouldBeRejected() {
        WarZoneSnapshot snapshot = groupedSnapshot("activity_a", 20, 10);
        PlacementPolicy policy = policy("activity_a", 0,
                List.of(new PinOverride.AllGroups("cross-other")));
        List<CrossNodeInfo> nodes = List.of(primary("cross-other", "default", 1, "activity_b"));

        try {
            ShardPlacementCalculator.plan(snapshot, policy, nodes, Optional.empty());
            fail("指定到没装该玩法的节点必须拒绝");
        } catch (PlacementException expected) {
            assertTrue(expected.has(PlacementCode.CAPABILITY_MISMATCH));
            assertTrue(expected.getMessage().contains("activity_a"));
        }
    }

    @Test
    public void pinToUnknownNodeShouldBeRejected() {
        WarZoneSnapshot snapshot = groupedSnapshot("activity_a", 20, 10);
        PlacementPolicy policy = policy("activity_a", 0,
                List.of(new PinOverride.AllGroups("cross-404")));

        try {
            ShardPlacementCalculator.plan(snapshot, policy,
                    List.of(primary("cross-1", "default", 1, "activity_a")), Optional.empty());
            fail("指定到没注册的节点必须拒绝");
        } catch (PlacementException expected) {
            assertTrue(expected.has(PlacementCode.UNKNOWN_NODE));
            assertTrue("消息要列出已注册的节点，实际：" + expected.getMessage(),
                    expected.getMessage().contains("cross-404") && expected.getMessage().contains("cross-1"));
        }
    }

    @Test
    public void conflictingPinsShouldBeRejected() {
        WarZoneSnapshot snapshot = groupedSnapshot("activity_a", 20, 10);
        PlacementPolicy policy = policy("activity_a", 0, List.of(
                new PinOverride.SpecificGroup(0, "cross-1"),
                new PinOverride.AllGroups("cross-2")));
        List<CrossNodeInfo> nodes = List.of(
                primary("cross-1", "default", 1, "activity_a"),
                primary("cross-2", "default", 1, "activity_a"));

        try {
            ShardPlacementCalculator.plan(snapshot, policy, nodes, Optional.empty());
            fail("同一组被指向不同节点必须拒绝");
        } catch (PlacementException expected) {
            assertTrue(expected.has(PlacementCode.CONFLICTING_PIN));
            assertTrue(expected.getMessage().contains("第 0 组"));
        }
    }

    @Test
    public void insufficientCapacityShouldBeRejectedNotSilentlyOverloaded() {
        // 300 服、每 10 服一组 → 30 组；两台各 100 服只能容纳 20 组。
        WarZoneSnapshot snapshot = groupedSnapshot("activity_a", 300, 10);
        PlacementPolicy policy = policy("activity_a", 100, List.of());
        List<CrossNodeInfo> nodes = List.of(
                primary("cross-1", "default", 1, "activity_a"),
                primary("cross-2", "default", 1, "activity_a"));

        try {
            ShardPlacementCalculator.plan(snapshot, policy, nodes, Optional.empty());
            fail("容量不足必须响亮失败，不能静默超载");
        } catch (PlacementException expected) {
            assertTrue(expected.has(PlacementCode.INSUFFICIENT_CAPACITY));
            assertTrue("消息要给出第几组与上限，实际：" + expected.getMessage(),
                    expected.getMessage().contains("第 20 组")
                            && expected.getMessage().contains("maxZonesPerNode=100"));
        }
    }

    @Test
    public void standbyNodeShouldNeverBeAutoAssigned() {
        // 数量足够多组、用权重均衡：若 STANDBY 被误当作候选，组会摊到两台；正确行为是全部落在唯一 PRIMARY。
        WarZoneSnapshot snapshot = groupedSnapshot("activity_a", 40, 10);
        PlacementPolicy policy = weightedPolicy("activity_a", 0, false);
        List<CrossNodeInfo> nodes = List.of(
                primary("cross-1", "default", 1, "activity_a"),
                standby("cross-2", "default", "activity_a"));

        PlacementPlan plan = ShardPlacementCalculator.plan(snapshot, policy, nodes, Optional.empty());

        assertEquals(4, plan.groupCount());
        assertTrue("STANDBY 只在接管/切主时被指派：" + plan.placements(),
                plan.placements().stream().allMatch(p -> p.ownerNodeId().equals("cross-1")));
    }

    @Test
    public void downOrDrainingPrimaryShouldNotBeEligible() {
        WarZoneSnapshot snapshot = groupedSnapshot("activity_a", 20, 10);
        PlacementPolicy policy = policy("activity_a", 0, List.of());
        List<CrossNodeInfo> nodes = List.of(
                node("cross-1", CrossNodeRole.PRIMARY, CrossNodeStatus.DRAINING, "default", 1, "activity_a"),
                node("cross-2", CrossNodeRole.PRIMARY, CrossNodeStatus.DOWN, "default", 1, "activity_a"));

        try {
            ShardPlacementCalculator.plan(snapshot, policy, nodes, Optional.empty());
            fail("没有可用 PRIMARY 时必须拒绝");
        } catch (PlacementException expected) {
            assertTrue(expected.has(PlacementCode.NO_ELIGIBLE_NODE));
        }
    }

    // ------------------------------------------------------------------ 权重均衡与确定性

    @Test
    public void weightedBalanceShouldBeDeterministicRegardlessOfNodeInputOrder() {
        WarZoneSnapshot snapshot = groupedSnapshot("activity_a", 60, 10);
        PlacementPolicy policy = weightedPolicy("activity_a", 0, false);
        List<CrossNodeInfo> forward = Arrays.asList(
                primary("cross-1", "default", 1, "activity_a"),
                primary("cross-2", "default", 3, "activity_a"));
        List<CrossNodeInfo> backward = new ArrayList<>(forward);
        Collections.reverse(backward);

        PlacementPlan first = ShardPlacementCalculator.plan(snapshot, policy, forward, Optional.empty());
        PlacementPlan second = ShardPlacementCalculator.plan(snapshot, policy, backward, Optional.empty());

        assertEquals("节点入参顺序不能改变承载方案", first.placements(), second.placements());
        assertEquals(first.digest(), second.digest());

        int onLight = 0;
        int onHeavy = 0;
        for (GroupPlacement placement : first.placements()) {
            if (placement.ownerNodeId().equals("cross-1")) {
                onLight += 10;
            } else {
                onHeavy += 10;
            }
        }
        assertTrue("权重更高的节点应承载更多区服：light=" + onLight + " heavy=" + onHeavy, onHeavy > onLight);
    }

    @Test
    public void stickyShouldKeepPreviousOwnerWhenItStillFits() {
        // 上一版把 4 个组全放在 cross-2；重新均衡会把它们摊到两台。开粘滞后必须保持不动。
        WarZoneSnapshot snapshot = groupedSnapshot("activity_a", 40, 10);
        PlacementPolicy policy = weightedPolicy("activity_a", 0, true);
        List<CrossNodeInfo> nodes = List.of(
                primary("cross-1", "default", 1, "activity_a"),
                primary("cross-2", "default", 1, "activity_a"));

        List<GroupPlacement> previousPlacements = new ArrayList<>();
        for (int groupIndex = 0; groupIndex < 4; groupIndex++) {
            previousPlacements.add(new GroupPlacement(groupIndex, "cross-2", 1L));
        }
        PlacementSnapshot previous = new PlacementSnapshot("activity_a", 1L, 1L, 1L, previousPlacements,
                PlacementDigest.of("activity_a", 1L, 1L, previousPlacements));

        PlacementPlan again = ShardPlacementCalculator.plan(snapshot, policy, nodes, Optional.of(previous));

        assertEquals("粘滞开启且容量允许时，承载归属不应改变", previous.placements(), again.placements());
        assertTrue(again.diff().empty());

        PlacementPolicy noSticky = weightedPolicy("activity_a", 0, false);
        PlacementPlan balanced = ShardPlacementCalculator.plan(snapshot, noSticky, nodes, Optional.of(previous));
        assertNotEquals("关闭粘滞时应当重新均衡", again.placements(), balanced.placements());
    }

    // ------------------------------------------------------------------ 代次

    @Test
    public void epochShouldStayWhenOwnerIsUnchangedAndBumpWhenOwnerChanges() {
        WarZoneSnapshot snapshot = groupedSnapshot("activity_a", 20, 10);
        List<CrossNodeInfo> nodes = List.of(
                primary("cross-1", "default", 1, "activity_a"),
                primary("cross-2", "default", 1, "activity_a"));

        PlacementSnapshot previous = new PlacementSnapshot("activity_a", 1L, 7L, 1L,
                List.of(new GroupPlacement(0, "cross-2", 3L), new GroupPlacement(1, "cross-2", 5L)),
                PlacementDigest.of("activity_a", 1L, 1L,
                        List.of(new GroupPlacement(0, "cross-2", 3L), new GroupPlacement(1, "cross-2", 5L))));

        PlacementPlan pinnedToCross1 = ShardPlacementCalculator.plan(snapshot,
                policy("activity_a", 0, List.of(new PinOverride.AllGroups("cross-1"))), nodes, Optional.of(previous));

        assertEquals("换节点时代次必须 +1", 4L, pinnedToCross1.placementOf(0).orElseThrow().ownerEpoch());
        assertEquals(6L, pinnedToCross1.placementOf(1).orElseThrow().ownerEpoch());
        assertEquals(2, pinnedToCross1.diff().moves().size());
        assertTrue("换节点意味着可能需要搬数据", pinnedToCross1.diff().requiresDataHandoff());
    }

    @Test
    public void previousPlacementFromAnotherSnapshotVersionShouldBeRejected() {
        WarZoneSnapshot snapshot = groupedSnapshot("activity_a", 20, 10);
        PlacementSnapshot previous = new PlacementSnapshot("activity_a", 2L, 1L, 1L,
                List.of(new GroupPlacement(0, "cross-1", 1L)),
                PlacementDigest.of("activity_a", 2L, 1L, List.of(new GroupPlacement(0, "cross-1", 1L))));

        try {
            ShardPlacementCalculator.plan(snapshot, policy("activity_a", 0, List.of()),
                    List.of(primary("cross-1", "default", 1, "activity_a")), Optional.of(previous));
            fail("跨战区版本沿用上一版承载方案必须拒绝");
        } catch (PlacementException expected) {
            assertTrue(expected.has(PlacementCode.PREVIOUS_VERSION_MISMATCH));
        }
    }

    // ------------------------------------------------------------------ 摘要

    @Test
    public void digestShouldIgnoreAddressAndGenerationButFollowOwnerMapping() {
        WarZoneSnapshot snapshot = groupedSnapshot("activity_a", 20, 10);
        PlacementPolicy policy = policy("activity_a", 0, List.of());

        CrossNodeInfo one = new CrossNodeInfo("cross-1", CrossNodeRole.PRIMARY, CrossNodeStatus.UP,
                java.util.Set.of("default"), java.util.Set.of("activity_a"), 1, "10.0.0.1", 9101, 1L);
        CrossNodeInfo two = new CrossNodeInfo("cross-1", CrossNodeRole.PRIMARY, CrossNodeStatus.UP,
                java.util.Set.of("default"), java.util.Set.of("activity_a"), 1, "10.0.0.9", 9999, 42L);

        PlacementPlan first = ShardPlacementCalculator.plan(snapshot, policy, List.of(one), Optional.empty());
        PlacementPlan second = ShardPlacementCalculator.plan(snapshot, policy, List.of(two), Optional.empty());

        assertEquals("换机器 / 重启不该改变承载摘要", first.digest(), second.digest());

        PlacementPlan onOtherNode = ShardPlacementCalculator.plan(snapshot, policy,
                List.of(primary("cross-2", "default", 1, "activity_a")), Optional.empty());
        assertNotEquals("换承载节点必须改变摘要", first.digest(), onOtherNode.digest());
    }

    @Test
    public void planShouldExposeSnapshotWithMatchingDigest() {
        WarZoneSnapshot snapshot = groupedSnapshot("activity_a", 20, 10);
        PlacementPlan plan = ShardPlacementCalculator.plan(snapshot, policy("activity_a", 0, List.of()),
                List.of(primary("cross-1", "default", 1, "activity_a")), Optional.empty());

        PlacementSnapshot published = plan.toSnapshot(3L);

        assertEquals(3L, published.placementVersion());
        assertEquals(plan.placements(), published.placements());
        assertTrue(published.digestMatches());
        assertEquals(plan.digest(), published.digest());
    }

    @Test
    public void purposeMismatchBetweenPolicyAndSnapshotShouldBeRejected() {
        WarZoneSnapshot snapshot = groupedSnapshot("activity_a", 20, 10);
        try {
            ShardPlacementCalculator.plan(snapshot, policy("activity_b", 0, List.of()),
                    List.of(primary("cross-1", "default", 1, "activity_b")), Optional.empty());
            fail("策略与快照用途不一致必须拒绝");
        } catch (PlacementException expected) {
            assertTrue(expected.has(PlacementCode.PURPOSE_MISMATCH));
        }
    }

    @Test
    public void duplicateNodeIdShouldBeRejected() {
        WarZoneSnapshot snapshot = groupedSnapshot("activity_a", 20, 10);
        List<CrossNodeInfo> nodes = List.of(
                primary("cross-1", "default", 1, "activity_a"),
                primary("cross-1", "default", 1, "activity_a"));

        try {
            ShardPlacementCalculator.plan(snapshot, policy("activity_a", 0, List.of()), nodes, Optional.empty());
            fail("同一 nodeId 两份登记必须拒绝");
        } catch (PlacementException expected) {
            assertTrue(expected.has(PlacementCode.DUPLICATE_NODE));
        }
    }

    @Test
    public void emptySnapshotShouldProduceEmptyPlan() {
        WarZoneSnapshot snapshot = snapshot("global_core",
                Fixtures.singletonGlobal("global_core", "p", 1L, true), zones(0));
        PlacementPlan plan = ShardPlacementCalculator.plan(snapshot, policy("global_core", 0, List.of()),
                List.of(), Optional.empty());

        assertTrue(plan.placements().isEmpty());
        assertFalse(plan.digest().isEmpty());
    }
}
