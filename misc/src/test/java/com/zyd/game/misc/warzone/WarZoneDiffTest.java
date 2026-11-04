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
 * 变化说明（{@link WarZoneDiff}）的验收：新增/移除/换组三类的边界、排序、用途校验、摘要。
 *
 * <p>这条逻辑是「发布记录里记的差异」与「预览时看到的差异」的<b>唯一实现</b> ——
 * 如果它把「换组」算成「移除 + 新增」，事后追责时看到的记录会与页面完全不同。
 */
public class WarZoneDiffTest {

    private static final long T0 = 1_000L * Fixtures.DAY;
    private static final long BASIS = T0 + 10 * Fixtures.DAY;

    private static ZoneDirectorySnapshot directory() {
        return Fixtures.directory(1L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0, ZoneStatus.OPEN, 2),
                Fixtures.zone(3, T0, ZoneStatus.OPEN, 3),
                Fixtures.zone(4, T0, ZoneStatus.OPEN, 4));
    }

    private static WarZoneSnapshot snapshot(String periodKey, long version, List<List<Integer>> groups) {
        PartitionPlan plan = WarZonePartitionCalculator.plan(
                Fixtures.explicit("ranking", periodKey, 1L, groups), directory(), BASIS);
        return WarZoneSnapshot.of(plan, version, BASIS, -1L);
    }

    @Test
    public void identicalPartitionsShouldProduceEmptyDiff() {
        WarZoneSnapshot older = snapshot("p1", 1L, List.of(List.of(1, 2), List.of(3, 4)));
        WarZoneSnapshot newer = snapshot("p1", 2L, List.of(List.of(1, 2), List.of(3, 4)));
        WarZoneDiff diff = WarZoneDiff.between(older, newer);
        assertTrue(diff.empty());
        assertTrue(diff.addedZones().isEmpty());
        assertTrue(diff.removedZones().isEmpty());
        assertTrue(diff.moves().isEmpty());
        assertTrue("无变化要说清楚，实际：" + diff.summary(), diff.summary().contains("成员归属无变化"));
    }

    @Test
    public void movedZoneShouldBeReportedAsMoveNotAddRemove() {
        WarZoneSnapshot older = snapshot("p1", 1L, List.of(List.of(1, 2), List.of(3, 4)));
        WarZoneSnapshot newer = snapshot("p2", 2L, List.of(List.of(1, 2, 3), List.of(4)));
        WarZoneDiff diff = WarZoneDiff.between(older, newer);

        assertFalse(diff.empty());
        assertTrue("换组不能算成「移除 + 新增」，实际 added=" + diff.addedZones()
                + " removed=" + diff.removedZones(), diff.addedZones().isEmpty() && diff.removedZones().isEmpty());
        assertEquals(1, diff.moves().size());
        WarZoneDiff.ZoneMove move = diff.moves().get(0);
        assertEquals(3, move.zoneId());
        assertEquals(1, move.from().groupIndex());
        assertEquals(0, move.to().groupIndex());
        assertTrue("摘要要能读出「从第几组到第几组」，实际：" + diff.summary(),
                diff.summary().contains("3 第 1 组 → 第 0 组"));
    }

    @Test
    public void newlyIncludedZoneShouldBeAdded() {
        ZoneDirectorySnapshot withClosed = Fixtures.directory(1L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0, ZoneStatus.OPEN, 2),
                Fixtures.zone(3, T0, ZoneStatus.CLOSED, 3),
                Fixtures.zone(4, T0, ZoneStatus.OPEN, 4));
        PartitionPlan olderPlan = WarZonePartitionCalculator.plan(
                Fixtures.explicit("ranking", "p1", 1L, List.of(List.of(1, 2), List.of(4))), withClosed, BASIS);
        WarZoneSnapshot older = WarZoneSnapshot.of(olderPlan, 1L, BASIS, -1L);
        WarZoneSnapshot newer = snapshot("p2", 2L, List.of(List.of(1, 2), List.of(3, 4)));

        WarZoneDiff diff = WarZoneDiff.between(older, newer);
        assertEquals("以前被排除、现在进入战区，算「新增」", List.of(3), diff.addedZones());
        assertTrue(diff.removedZones().isEmpty());
        assertTrue(diff.summary().contains("新增 1 个 [3]"));
    }

    @Test
    public void newlyExcludedZoneShouldBeRemoved() {
        WarZoneSnapshot older = snapshot("p1", 1L, List.of(List.of(1, 2), List.of(3, 4)));
        ZoneDirectorySnapshot withClosed = Fixtures.directory(1L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0, ZoneStatus.OPEN, 2),
                Fixtures.zone(3, T0, ZoneStatus.CLOSED, 3),
                Fixtures.zone(4, T0, ZoneStatus.OPEN, 4));
        PartitionPlan newerPlan = WarZonePartitionCalculator.plan(
                Fixtures.explicit("ranking", "p2", 1L, List.of(List.of(1, 2), List.of(4))), withClosed, BASIS);
        WarZoneSnapshot newer = WarZoneSnapshot.of(newerPlan, 2L, BASIS, -1L);

        WarZoneDiff diff = WarZoneDiff.between(older, newer);
        assertEquals(List.of(3), diff.removedZones());
        assertTrue(diff.summary().contains("移除 1 个 [3]"));
    }

    @Test
    public void diffShouldBeSortedByZoneId() {
        WarZoneSnapshot older = snapshot("p1", 1L, List.of(List.of(4, 3), List.of(2, 1)));
        WarZoneSnapshot newer = snapshot("p2", 2L, List.of(List.of(1, 2), List.of(3, 4)));
        WarZoneDiff diff = WarZoneDiff.between(older, newer);
        assertEquals(4, diff.moves().size());
        assertEquals(List.of(1, 2, 3, 4),
                List.of(diff.moves().get(0).zoneId(), diff.moves().get(1).zoneId(),
                        diff.moves().get(2).zoneId(), diff.moves().get(3).zoneId()));
    }

    @Test
    public void comparingDifferentPurposesShouldBeRejected() {
        WarZoneSnapshot older = snapshot("p1", 1L, List.of(List.of(1, 2), List.of(3, 4)));
        PartitionPlan other = WarZonePartitionCalculator.plan(
                Fixtures.explicit("cross_event", "p2", 1L, List.of(List.of(1, 2), List.of(3, 4))), directory(),
                BASIS);
        WarZoneSnapshot newer = WarZoneSnapshot.of(other, 2L, BASIS, -1L);
        try {
            WarZoneDiff.between(older, newer);
            fail("不同用途之间比较必须拒绝（静默返回「全变了」会被当成内容问题去查）");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息要带两个用途，实际：" + expected.getMessage(),
                    expected.getMessage().contains("ranking") && expected.getMessage().contains("cross_event"));
        }
    }

    @Test
    public void previewDiffShouldComparePlanAgainstCurrentSnapshot() {
        WarZoneSnapshot current = snapshot("p1", 1L, List.of(List.of(1, 2), List.of(3, 4)));
        PartitionPlan proposed = WarZonePartitionCalculator.plan(
                Fixtures.explicit("ranking", "p2", 1L, List.of(List.of(1, 2, 3), List.of(4))), directory(), BASIS);

        WarZoneDiff diff = WarZoneDiff.between(proposed, current);
        assertEquals("ranking", diff.purpose());
        assertEquals("周期取新版本的", "p2", diff.periodKey());
        assertEquals(1, diff.moves().size());
        assertEquals(3, diff.moves().get(0).zoneId());
    }

    @Test
    public void diffAgainstCurrentShouldBeEmptyWhenPlanMatches() {
        WarZoneSnapshot current = snapshot("p1", 1L, List.of(List.of(1, 2), List.of(3, 4)));
        PartitionPlan same = WarZonePartitionCalculator.plan(
                Fixtures.explicit("ranking", "p2", 1L, List.of(List.of(1, 2), List.of(3, 4))), directory(), BASIS);
        assertTrue("内容相同（只有周期不同）时应为空差异", WarZoneDiff.between(same, current).empty());
    }
}