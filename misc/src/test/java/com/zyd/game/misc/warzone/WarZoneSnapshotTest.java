package com.zyd.game.misc.warzone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.zyd.game.misc.Fixtures;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneStatus;

/**
 * 已发布快照的验收：<b>预览摘要 == 发布摘要</b>、摘要可重算、生效区间边界、反向索引。
 *
 * <p>「预览摘要 == 发布摘要」这一条曾经不成立（快照摘要把 periodKey 的位置换成了
 * snapshotVersion），后果是 GM 的差异预览永远显示「内容全变了」，而没有任何链路报错 ——
 * 所以这里不是「顺手加一条断言」，它是这条契约的唯一守卫。
 */
public class WarZoneSnapshotTest {

    private static final long T0 = 1_000L * Fixtures.DAY;
    private static final long BASIS = T0 + 10 * Fixtures.DAY;

    private static PartitionPlan plan() {
        ZoneDirectorySnapshot directory = Fixtures.directory(3L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0 + Fixtures.DAY, ZoneStatus.OPEN, 2),
                Fixtures.zone(3, T0 + 2 * Fixtures.DAY, ZoneStatus.CLOSED, 3));
        return WarZonePartitionCalculator.plan(
                Fixtures.explicit("ranking", "2026-11-03", 5L, List.of(List.of(1, 2))), directory, BASIS);
    }

    @Test
    public void snapshotShouldKeepPlanDigest() {
        PartitionPlan plan = plan();
        WarZoneSnapshot snapshot = WarZoneSnapshot.of(plan, 1L, BASIS, -1L);
        assertEquals("预览与发布的摘要必须是同一个口径", plan.digest(), snapshot.digest());
        assertTrue(snapshot.digestMatches());
        assertEquals("2026-11-03", snapshot.periodKey());
        assertEquals(3L, snapshot.directoryVersion());
        assertEquals(5L, snapshot.ruleVersion());
    }

    @Test
    public void digestShouldChangeWhenMembersChange() {
        PartitionPlan plan = plan();
        WarZoneSnapshot snapshot = WarZoneSnapshot.of(plan, 1L, BASIS, -1L);
        List<WarZone> changed = new ArrayList<>();
        changed.add(new WarZone(new WarZoneRef("ranking", "2026-11-03", 0), List.of(1), List.of(1)));
        WarZoneSnapshot tampered = new WarZoneSnapshot("ranking", "2026-11-03", 1L, 3L, 5L, BASIS, -1L,
                changed, snapshot.digest());
        assertFalse("成员变了摘要必须不匹配", tampered.digestMatches());
    }

    @Test
    public void digestShouldIgnoreEffectiveWindow() {
        PartitionPlan plan = plan();
        WarZoneSnapshot early = WarZoneSnapshot.of(plan, 1L, BASIS, BASIS + Fixtures.DAY);
        WarZoneSnapshot later = WarZoneSnapshot.of(plan, 2L, BASIS + 100 * Fixtures.DAY, -1L);
        assertEquals("摘要描述内容，不描述何时生效", early.digest(), later.digest());
    }

    @Test
    public void digestShouldIgnoreMemberInputOrder() {
        PartitionPlan plan = plan();
        WarZoneSnapshot snapshot = WarZoneSnapshot.of(plan, 1L, BASIS, -1L);
        List<WarZone> reordered = new ArrayList<>();
        reordered.add(new WarZone(new WarZoneRef("ranking", "2026-11-03", 0), List.of(2, 1), List.of(2, 1)));
        WarZoneSnapshot rebuilt = new WarZoneSnapshot("ranking", "2026-11-03", 1L, 3L, 5L, BASIS, -1L,
                reordered, snapshot.digest());
        assertTrue("成员顺序不能进摘要", rebuilt.digestMatches());
    }

    @Test
    public void effectiveWindowShouldBeLeftClosedRightOpen() {
        WarZoneSnapshot snapshot = WarZoneSnapshot.of(plan(), 1L, BASIS, BASIS + Fixtures.DAY);
        assertFalse("起点之前不生效", snapshot.effectiveAt(BASIS - 1));
        assertTrue("起点当刻生效", snapshot.effectiveAt(BASIS));
        assertTrue("终点前一毫秒仍生效", snapshot.effectiveAt(BASIS + Fixtures.DAY - 1));
        assertFalse("终点当刻不生效", snapshot.effectiveAt(BASIS + Fixtures.DAY));
    }

    @Test
    public void openEndedWindowShouldStayEffectiveForever() {
        WarZoneSnapshot snapshot = WarZoneSnapshot.of(plan(), 1L, BASIS, -1L);
        assertTrue(snapshot.effectiveAt(BASIS));
        assertTrue(snapshot.effectiveAt(BASIS + 10_000 * Fixtures.DAY));
    }

    @Test
    public void emptyWindowShouldBeRejected() {
        try {
            WarZoneSnapshot.of(plan(), 1L, BASIS, BASIS);
            fail("空生效区间必须拒绝（否则该版本永远不会被选中，而发布却成功了）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("生效区间必须非空"));
        }
    }

    @Test
    public void reverseIndexShouldReturnNullForExcludedZone() {
        WarZoneSnapshot snapshot = WarZoneSnapshot.of(plan(), 1L, BASIS, -1L);
        assertEquals(new WarZoneRef("ranking", "2026-11-03", 0), snapshot.warZoneOf(1));
        assertNull("被排除的服返回 null 是合法结果（预览里有原因）", snapshot.warZoneOf(3));
    }

    @Test
    public void warZoneShouldBeLookedUpByRef() {
        WarZoneSnapshot snapshot = WarZoneSnapshot.of(plan(), 1L, BASIS, -1L);
        WarZone warZone = snapshot.warZone(new WarZoneRef("ranking", "2026-11-03", 0));
        assertNotNull(warZone);
        assertEquals(List.of(1, 2), warZone.zoneIds());
        assertNull(snapshot.warZone(new WarZoneRef("ranking", "2026-11-03", 9)));
    }

    @Test
    public void duplicateZoneAcrossWarZonesShouldBeRejected() {
        List<WarZone> warZones = List.of(
                new WarZone(new WarZoneRef("ranking", "p", 0), List.of(1, 2), List.of(1, 2)),
                new WarZone(new WarZoneRef("ranking", "p", 1), List.of(2, 3), List.of(2, 3)));
        try {
            new WarZoneSnapshot("ranking", "p", 1L, 1L, 1L, 0L, -1L, warZones, "digest");
            fail("同一 zoneId 出现在两个战区必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("出现在多个战区"));
        }
    }

    @Test
    public void periodKeyMismatchShouldBeRejected() {
        List<WarZone> warZones = List.of(
                new WarZone(new WarZoneRef("ranking", "2026-11-04", 0), List.of(1), List.of(1)));
        try {
            new WarZoneSnapshot("ranking", "2026-11-03", 1L, 1L, 1L, 0L, -1L, warZones, "digest");
            fail("成员周期与快照周期不一致必须拒绝（否则「按周期查」与「按成员查」两套说法）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("周期与快照不一致"));
        }
    }

    @Test
    public void warZonesShouldBeSortedByGroupIndex() {
        List<WarZone> warZones = List.of(
                new WarZone(new WarZoneRef("ranking", "p", 2), List.of(5), List.of(5)),
                new WarZone(new WarZoneRef("ranking", "p", 0), List.of(1), List.of(1)));
        WarZoneSnapshot snapshot = new WarZoneSnapshot("ranking", "p", 1L, 1L, 1L, 0L, -1L, warZones, "digest");
        assertEquals(0, snapshot.warZones().get(0).ref().groupIndex());
        assertEquals(2, snapshot.warZones().get(1).ref().groupIndex());
    }

    @Test
    public void partitionPlanShouldConvertToWarZonesWithIdentity() {
        PartitionPlan plan = plan();
        List<WarZone> warZones = plan.toWarZones();
        assertEquals(1, warZones.size());
        assertEquals(new WarZoneRef("ranking", "2026-11-03", 0), warZones.get(0).ref());
        assertEquals(List.of(1, 2), warZones.get(0).zoneIds());
        assertEquals(List.of(1, 2), warZones.get(0).resourceIds());
    }
}