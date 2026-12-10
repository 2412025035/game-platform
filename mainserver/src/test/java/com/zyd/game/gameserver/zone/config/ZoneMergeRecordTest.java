package com.zyd.game.gameserver.zone.config;

import org.junit.Test;

import java.util.Arrays;
import java.util.Date;
import java.util.List;

import static org.junit.Assert.*;

/**
 * {@link ZoneMergeRecord} 与 {@link ZoneLoader.ZoneImageInfo}（纯逻辑）。
 *
 * <h2>为什么值得单独测</h2>
 * 合服记录决定"这个单元是不是被合进来的"（{@code Zone#isZoneMerge()}）以及"并之前是哪些服"。
 * 读错的表现是"合过服的区服在活动里被当成没合过"或"活动按错的成员范围发奖"，都不会抛异常。
 * 心跳快照本身是纯数据，测的是"字段没接错位"（在线数/上限/镜像号三者最容易串）。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link ZoneMergeRecord#mergedInto(int)} 改成比较 {@code fromZoneRIdList.contains} →
 * {@link #mergedIntoMatchesTheTargetResource()} 红；改回即绿。
 */
public class ZoneMergeRecordTest {

    private static ZoneMergeRecord record(String task, int toZoneRId, List<Integer> fromZoneRIds,
                                          List<Integer> toZoneIds, List<Integer> fromZoneIds,
                                          boolean enableActivity) {
        return new ZoneMergeRecord(task, new Date(1_700_000_000_000L), fromZoneRIds, toZoneRId,
                toZoneIds, fromZoneIds, enableActivity);
    }

    @Test
    public void mergedIntoMatchesTheTargetResource() {
        ZoneMergeRecord merge = record("t1", 70, Arrays.asList(60, 61), Arrays.asList(7),
                Arrays.asList(1, 2), true);
        assertTrue("目标是 70", merge.mergedInto(70));
        assertFalse("来源 60 不是目标", merge.mergedInto(60));
        assertEquals("目标单元 id 原样暴露（Zone#isZoneMerge 用它）", 70, merge.toZoneRId);
    }

    @Test
    public void listsAreCopiedAndReadOnly() {
        List<Integer> fromZoneIds = new java.util.ArrayList<Integer>(Arrays.asList(1, 2));
        ZoneMergeRecord merge = record("t1", 70, Arrays.asList(60), Arrays.asList(7), fromZoneIds, true);
        fromZoneIds.add(3);
        assertEquals("构造时复制，外部再改不影响记录", Arrays.asList(1, 2), merge.fromZoneIdList);
        try {
            merge.fromZoneIdList.add(9);
            fail("合服记录是配置快照，列表必须只读");
        } catch (UnsupportedOperationException expected) {
            // 预期
        }
    }

    @Test
    public void equalityCoversAllFields() {
        ZoneMergeRecord base = record("t1", 70, Arrays.asList(60), Arrays.asList(7), Arrays.asList(1), true);
        ZoneMergeRecord same = record("t1", 70, Arrays.asList(60), Arrays.asList(7), Arrays.asList(1), true);
        assertEquals(base, same);
        assertEquals(base.hashCode(), same.hashCode());

        assertNotEquals("enableActivity 不同", base,
                record("t1", 70, Arrays.asList(60), Arrays.asList(7), Arrays.asList(1), false));
        assertNotEquals("目标单元不同", base,
                record("t1", 71, Arrays.asList(60), Arrays.asList(7), Arrays.asList(1), true));
        assertNotEquals("来源不同", base,
                record("t1", 70, Arrays.asList(61), Arrays.asList(7), Arrays.asList(1), true));
        assertTrue(base.toString().contains("toZoneRId=70"));
    }

    @Test
    public void nullListsBecomeEmpty() {
        ZoneMergeRecord merge = record("t1", 70, null, null, null, true);
        assertTrue(merge.fromZoneRIdList.isEmpty());
        assertTrue(merge.toZoneIdList.isEmpty());
        assertTrue(merge.fromZoneIdList.isEmpty());
    }

    @Test
    public void imageInfoKeepsFieldOrder() {
        ZoneLoader.ZoneImageInfo info = new ZoneLoader.ZoneImageInfo(7, 2, "10.0.0.1", 9000, 123, 5000);
        assertEquals("zoneId 与 imageId 不能串（ZoneState 的主键是这两个）", 7, info.zoneId);
        assertEquals(2, info.imageId);
        assertEquals("10.0.0.1", info.host);
        assertEquals(9000, info.port);
        assertEquals("在线数", 123, info.curUserCount);
        assertEquals("上限", 5000, info.maxUserCount);
        assertTrue(info.toString().contains("imageId=2"));
    }
}
