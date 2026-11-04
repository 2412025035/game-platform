package com.zyd.game.misc.zone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.misc.Fixtures;

/**
 * 目录快照的<b>构造期不变量</b>：违反即抛，不做「尽量兼容」。
 *
 * <p>这些不变量是下游全部计算的前提 —— 目录里 zoneId 重复之后，
 * 「按 id 查」返回哪一个就没有定义了，而那种不确定性不会在计算时暴露，
 * 只会在两个进程算出不同战区时暴露。
 */
public class ZoneDirectorySnapshotTest {

    @Test
    public void duplicateZoneIdShouldBeRejected() {
        try {
            Fixtures.directory(1L, 0L,
                    Fixtures.zone(1, 0L, ZoneStatus.OPEN, 1),
                    Fixtures.zone(1, 0L, ZoneStatus.OPEN, 2));
            fail("zoneId 重复必须拒绝");
        } catch (ZoneDirectoryException expected) {
            assertTrue("消息要指名重复的 zoneId，实际：" + expected.getMessage(),
                    expected.getMessage().contains("zoneId 重复"));
        }
    }

    @Test
    public void resourceReferencingUnknownZoneShouldBeRejected() {
        try {
            Fixtures.directoryWith(1L, 0L,
                    List.of(Fixtures.zone(1, 0L, ZoneStatus.OPEN, 1)),
                    List.of(Fixtures.resource(9, 1, 2)));
            fail("合服单元引用了目录里不存在的 zoneId 必须拒绝");
        } catch (ZoneDirectoryException expected) {
            assertTrue("消息要指名单元与 zoneId，实际：" + expected.getMessage(),
                    expected.getMessage().contains("合服单元 9") && expected.getMessage().contains("zoneId=2"));
        }
    }

    @Test
    public void zoneInTwoResourcesShouldBeRejected() {
        try {
            Fixtures.directoryWith(1L, 0L,
                    List.of(Fixtures.zone(1, 0L, ZoneStatus.OPEN, 1)),
                    List.of(Fixtures.resource(1, 1), Fixtures.resource(2, 1)));
            fail("同一 zoneId 属于两个合服单元必须拒绝");
        } catch (ZoneDirectoryException expected) {
            assertTrue("消息要指名冲突的两个单元，实际：" + expected.getMessage(),
                    expected.getMessage().contains("同时属于两个合服单元"));
        }
    }

    @Test
    public void zonesShouldBeSortedByIdRegardlessOfInputOrder() {
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, 0L,
                Fixtures.zone(3, 0L, ZoneStatus.OPEN, 3),
                Fixtures.zone(1, 0L, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, 0L, ZoneStatus.OPEN, 2));
        assertEquals(List.of(1, 2, 3), directory.allZoneIds());
        assertEquals(1, directory.zone(1).zoneId());
    }

    @Test
    public void unknownZoneLookupShouldThrowInsteadOfReturningNull() {
        ZoneDirectorySnapshot directory = Fixtures.directory(7L, 0L, Fixtures.zone(1, 0L, ZoneStatus.OPEN, 1));
        try {
            directory.zone(2);
            fail("未知 zoneId 必须抛，不能返回 null（否则下游会把「少一个服」静默跳过）");
        } catch (ZoneDirectoryException expected) {
            assertTrue("消息要带目录版本，实际：" + expected.getMessage(),
                    expected.getMessage().contains("版本 7") && expected.getMessage().contains("zoneId=2"));
        }
        assertFalse(directory.contains(2));
    }

    @Test
    public void resourceGroupsShouldBeOrderedAndImmutable() {
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, 0L,
                Fixtures.zone(5, 0L, ZoneStatus.OPEN, 20),
                Fixtures.zone(4, 0L, ZoneStatus.OPEN, 20),
                Fixtures.zone(1, 0L, ZoneStatus.OPEN, 10));
        Map<Integer, List<Integer>> groups = directory.resourceGroups();
        assertEquals(new ArrayList<>(Arrays.asList(10, 20)), new ArrayList<>(groups.keySet()));
        assertEquals(List.of(4, 5), groups.get(20));
        assertEquals(List.of(1), groups.get(10));
        try {
            groups.get(20).add(99);
            fail("分组列表必须不可变");
        } catch (UnsupportedOperationException expected) {
            // 预期：调用方拿到的是快照，不是可改的视图
        }
    }

    @Test
    public void singleZoneResourceShouldFallBackToItself() {
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, 0L, Fixtures.zone(1, 0L, ZoneStatus.OPEN, 1));
        assertEquals(List.of(1), directory.zoneIdsOfResource(1));
        assertEquals(1, directory.representativeZoneIdOfResource(1));
        assertEquals(1, directory.resourceOf(1));
    }

    @Test
    public void openDaysShouldUseBasisTimeNotWallClock() {
        long openTime = 1_000L * Fixtures.DAY;
        ZoneDefinition zone = Fixtures.zone(1, openTime, ZoneStatus.OPEN, 1);
        assertEquals(0L, zone.openDaysAt(openTime));
        assertEquals(3L, zone.openDaysAt(openTime + 4 * Fixtures.DAY - 1));
        assertEquals(4L, zone.openDaysAt(openTime + 4 * Fixtures.DAY));
        assertEquals(-1L, zone.openDaysAt(openTime - 1));
    }
}