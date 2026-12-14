package com.zyd.game.misc.warzone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;

import org.junit.Test;

import com.zyd.game.misc.Fixtures;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneStatus;

/**
 * 2026-12-07 新增的两种内层分片规则的验收：编号区间分组与全服唯一域。
 *
 * <p>所有时间都是显式常量，没有 {@code Thread.sleep}，也不读墙上时钟。
 */
public class ZoneRangeGroupedAndSingletonTest {

    private static final long T0 = 1_000L * Fixtures.DAY;

    private static ZoneDirectorySnapshot zones(int fromInclusive, int toInclusive) {
        java.util.List<com.zyd.game.misc.zone.ZoneDefinition> list = new java.util.ArrayList<>();
        for (int zoneId = fromInclusive; zoneId <= toInclusive; zoneId++) {
            list.add(Fixtures.zone(zoneId, T0, ZoneStatus.OPEN, zoneId));
        }
        return Fixtures.directory(7L, T0, list.toArray(new com.zyd.game.misc.zone.ZoneDefinition[0]));
    }

    // ------------------------------------------------------------------ 编号区间

    @Test
    public void eachRangeShouldBecomeOneGroupInListOrder() {
        ZoneDirectorySnapshot directory = zones(1, 30);
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                Fixtures.rangeGrouped("activity_a", "2026-W50", 1L, 0,
                        List.of(new int[] {21, 30}, new int[] {1, 10}, new int[] {11, 20})),
                directory, T0 + 10 * Fixtures.DAY);

        assertEquals(3, plan.groups().size());
        assertEquals("组号等于区间在列表里的顺序（不按编号排序，运营写什么顺序就是什么顺序）",
                List.of(21, 22, 23, 24, 25, 26, 27, 28, 29, 30), plan.groups().get(0).zoneIds());
        assertEquals(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10), plan.groups().get(1).zoneIds());
        assertEquals(0, plan.groups().get(0).groupIndex());
        assertEquals(2, plan.groups().get(2).groupIndex());
    }

    @Test
    public void rangeShouldExcludeClosedZonesOutsideRanges() {
        ZoneDirectorySnapshot directory = Fixtures.directory(7L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0, ZoneStatus.CLOSED, 2));
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                Fixtures.rangeGrouped("activity_a", "p", 1L, 0, List.of(new int[] {1, 10})),
                directory, T0 + 10 * Fixtures.DAY);
        assertEquals(1, plan.groups().size());
        assertEquals(List.of(1), plan.groups().get(0).zoneIds());
        assertEquals(1, plan.exclusions().size());
        assertEquals(2, plan.exclusions().get(0).zoneId());
        assertTrue("排除原因要能解释清楚，实际：" + plan.exclusions().get(0).reason(),
                plan.exclusions().get(0).reason().contains("CLOSED"));
    }

    @Test
    public void openZoneOutsideEveryRangeShouldBeReported() {
        ZoneDirectorySnapshot directory = Fixtures.directory(7L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(31, T0, ZoneStatus.OPEN, 31));
        try {
            WarZonePartitionCalculator.plan(
                    Fixtures.rangeGrouped("activity_a", "p", 1L, 0, List.of(new int[] {1, 10})),
                    directory, T0 + 10 * Fixtures.DAY);
            fail("OPEN 的服不在任何区间内必须拒绝（与显式名单同一条判据：漏覆盖必须可见）");
        } catch (WarZoneRuleException expected) {
            assertTrue(expected.has(ValidationCode.MISSING_ZONE));
            assertTrue("消息要指名 zoneId，实际：" + expected.getMessage(),
                    expected.getMessage().contains("zoneId=31"));
        }
    }

    @Test
    public void overlappingRangesShouldBeReported() {
        ZoneDirectorySnapshot directory = zones(1, 30);
        try {
            WarZonePartitionCalculator.plan(
                    Fixtures.rangeGrouped("activity_a", "p", 1L, 0,
                            List.of(new int[] {1, 20}, new int[] {11, 30})),
                    directory, T0 + 10 * Fixtures.DAY);
            fail("重叠区间必须拒绝：同一服同时属于两个区间，落哪组取决于遍历顺序");
        } catch (WarZoneRuleException expected) {
            assertTrue(expected.has(ValidationCode.OVERLAPPING_RANGE));
            assertTrue("消息要指名两个区间与一个具体 zoneId，实际：" + expected.getMessage(),
                    expected.getMessage().contains("1~20") && expected.getMessage().contains("11~30")
                            && expected.getMessage().contains("zoneId=11"));
        }
    }

    @Test
    public void mergeUnitStraddlingRangeBoundaryShouldBeReported() {
        // 合服单元 7 = 服 10 与 11，恰好被 1~10 / 11~20 切开。
        ZoneDirectorySnapshot directory = Fixtures.directory(7L, T0,
                Fixtures.zone(10, T0, ZoneStatus.OPEN, 7),
                Fixtures.zone(11, T0, ZoneStatus.OPEN, 7));
        try {
            WarZonePartitionCalculator.plan(
                    Fixtures.rangeGrouped("activity_a", "p", 1L, 0,
                            List.of(new int[] {1, 10}, new int[] {11, 20})),
                    directory, T0 + 10 * Fixtures.DAY);
            fail("横跨区间边界的合服单元必须拒绝：否则同一份数据被两个逻辑战区同时写");
        } catch (WarZoneRuleException expected) {
            assertTrue(expected.has(ValidationCode.MERGE_UNIT_SPLIT));
            assertTrue("消息要指名 resourceId 与两个成员，实际：" + expected.getMessage(),
                    expected.getMessage().contains("resourceId=7")
                            && expected.getMessage().contains("[10, 11]"));
        }
    }

    @Test
    public void rangeShouldRespectMinOpenDays() {
        ZoneDirectorySnapshot directory = Fixtures.directory(7L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0 + 9 * Fixtures.DAY, ZoneStatus.OPEN, 2));
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                Fixtures.rangeGrouped("activity_a", "p", 1L, 3, List.of(new int[] {1, 10})),
                directory, T0 + 4 * Fixtures.DAY);
        assertEquals(1, plan.groups().size());
        assertEquals(List.of(1), plan.groups().get(0).zoneIds());
        assertEquals(2, plan.exclusions().get(0).zoneId());
        assertTrue(plan.exclusions().get(0).reason().contains("3 天"));
    }

    @Test
    public void rangeMixingIsolationDomainsShouldBeReported() {
        ZoneDirectorySnapshot directory = Fixtures.directory(7L, T0,
                Fixtures.zoneIn(1, T0, ZoneStatus.OPEN, 1, "cn"),
                Fixtures.zoneIn(2, T0, ZoneStatus.OPEN, 2, "us"));
        try {
            WarZonePartitionCalculator.plan(
                    Fixtures.rangeGrouped("activity_a", "p", 1L, 0, List.of(new int[] {1, 10})),
                    directory, T0 + 10 * Fixtures.DAY);
            fail("同一区间混不同隔离域必须拒绝");
        } catch (WarZoneRuleException expected) {
            assertTrue(expected.has(ValidationCode.ISOLATION_VIOLATION));
            assertTrue(expected.getMessage().contains("cn") && expected.getMessage().contains("us"));
        }
    }

    @Test
    public void mergeUnitSplitShouldBeAllowedOnlyWhenRuleSaysSo() {
        // 合服单元 7 = 服 10 与 11。默认拒绝；规则显式允许后按各自区间拆开。
        ZoneDirectorySnapshot directory = Fixtures.directory(7L, T0,
                Fixtures.zone(10, T0, ZoneStatus.OPEN, 7),
                Fixtures.zone(11, T0, ZoneStatus.OPEN, 7));
        WarZoneRule strict = Fixtures.rangeGrouped("activity_a", "p", 1L, 0,
                List.of(new int[] {1, 10}, new int[] {11, 20}));
        try {
            WarZonePartitionCalculator.plan(strict, directory, T0 + 10 * Fixtures.DAY);
            fail("默认必须拒绝");
        } catch (WarZoneRuleException expected) {
            assertTrue(expected.has(ValidationCode.MERGE_UNIT_SPLIT));
        }

        WarZoneRule permissive = new WarZoneRule.ZoneRangeGrouped("activity_a", "p", 1L,
                List.of(new ZoneIdRange(1, 10), new ZoneIdRange(11, 20)), 0, java.util.Set.of(ZoneStatus.OPEN), true);
        PartitionPlan plan = WarZonePartitionCalculator.plan(permissive, directory, T0 + 10 * Fixtures.DAY);
        assertEquals(2, plan.groups().size());
        assertEquals(List.of(10), plan.groups().get(0).zoneIds());
        assertEquals(List.of(11), plan.groups().get(1).zoneIds());
        assertEquals("拆开后两个战区各自记录涉及的合服单元",
                List.of(7), plan.groups().get(0).resourceIds());
        assertEquals(List.of(7), plan.groups().get(1).resourceIds());
    }

    // ------------------------------------------------------------------ 全服唯一域

    @Test
    public void singletonShouldPutEveryEligibleZoneIntoGroupZero() {
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                Fixtures.singletonGlobal("global_core", "2026-W50", 1L, false),
                zones(1, 25), T0 + 10 * Fixtures.DAY);
        assertEquals(1, plan.groups().size());
        assertEquals(0, plan.groups().get(0).groupIndex());
        assertEquals("全服唯一域的成员应覆盖全部符合状态的服", 25, plan.groups().get(0).zoneIds().size());
        assertTrue(plan.exclusions().isEmpty());
    }

    @Test
    public void singletonWithoutEligibleZoneShouldFailUnlessExplicitlyAllowed() {
        ZoneDirectorySnapshot directory = Fixtures.directory(7L, T0,
                Fixtures.zone(1, T0, ZoneStatus.CLOSED, 1));
        try {
            WarZonePartitionCalculator.plan(Fixtures.singletonGlobal("global_core", "p", 1L, false),
                    directory, T0 + 10 * Fixtures.DAY);
            fail("没有选中任何单元时必须拒绝（否则「条件写错」会被当成「本期没有服」静默通过）");
        } catch (WarZoneRuleException expected) {
            assertTrue(expected.has(ValidationCode.EMPTY_GROUP));
            assertTrue("消息要提示 allowEmptyDirectory，实际：" + expected.getMessage(),
                    expected.getMessage().contains("allowEmptyDirectory"));
        }

        PartitionPlan empty = WarZonePartitionCalculator.plan(
                Fixtures.singletonGlobal("global_core", "p", 1L, true), directory, T0 + 10 * Fixtures.DAY);
        assertTrue(empty.groups().isEmpty());
        assertEquals(1, empty.exclusions().size());
        assertFalse(empty.digest().isEmpty());
    }

    @Test
    public void singletonMixingIsolationDomainsShouldBeReported() {
        ZoneDirectorySnapshot directory = Fixtures.directory(7L, T0,
                Fixtures.zoneIn(1, T0, ZoneStatus.OPEN, 1, "cn"),
                Fixtures.zoneIn(2, T0, ZoneStatus.OPEN, 2, "us"));
        try {
            WarZonePartitionCalculator.plan(Fixtures.singletonGlobal("global_core", "p", 1L, false),
                    directory, T0 + 10 * Fixtures.DAY);
            fail("全服唯一域混不同隔离域必须拒绝");
        } catch (WarZoneRuleException expected) {
            assertTrue(expected.has(ValidationCode.ISOLATION_VIOLATION));
        }
    }

    @Test
    public void singletonShouldExcludeZoneByStatusWithReason() {
        ZoneDirectorySnapshot directory = Fixtures.directory(7L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0, ZoneStatus.MAINTENANCE, 2));
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                Fixtures.singletonGlobal("global_core", "p", 1L, false), directory, T0 + 10 * Fixtures.DAY);
        assertEquals(List.of(1), plan.groups().get(0).zoneIds());
        assertTrue("维护中的服要进排除清单并写明状态，实际：" + plan.exclusions().get(0).reason(),
                plan.exclusions().get(0).reason().contains("MAINTENANCE"));
    }
}
