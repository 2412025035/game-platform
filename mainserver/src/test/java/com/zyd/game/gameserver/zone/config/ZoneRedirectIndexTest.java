package com.zyd.game.gameserver.zone.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.OptionalInt;

import org.junit.Test;

/**
 * {@link ZoneRedirectIndex} 的纯逻辑：老区号 → 目标单元，含多级合服与脏配置成环。
 *
 * <h2>为什么值得单独测</h2>
 * 它决定「合服后老区号能不能登录」。读错的表现不是抛异常，而是「登录回 PARAM_ERROR(101)」
 * 或「把人导到错的单元」——两者在日志里都与「区服不存在」一样。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link ZoneRedirectIndex#of(List)} 里的单元级跳转（{@code fromZoneRIdList}）删掉 →
 * {@link #chainedResourceMergeResolvesToTheFinalResource()} 红（停在中间单元 70）。
 */
public class ZoneRedirectIndexTest {

    private static ZoneMergeRecord record(String task, int toZoneRId, List<Integer> fromZoneRIds,
                                          List<Integer> toZoneIds, List<Integer> fromZoneIds) {
        return new ZoneMergeRecord(task, new Date(1_700_000_000_000L), fromZoneRIds, toZoneRId,
                toZoneIds, fromZoneIds, true);
    }

    @Test
    public void emptyOrNullRecordsGiveEmptyIndex() {
        assertTrue(ZoneRedirectIndex.of(null).targetResourceIdOf(1).isEmpty());
        assertTrue(ZoneRedirectIndex.of(Collections.emptyList()).targetResourceIdOf(1).isEmpty());
        assertEquals(0, ZoneRedirectIndex.empty().size());
    }

    @Test
    public void mapsOldZoneIdsToTargetResource() {
        ZoneRedirectIndex index = ZoneRedirectIndex.of(Collections.singletonList(
                record("t1", 70, Arrays.asList(60), Arrays.asList(7), Arrays.asList(1, 2))));
        assertEquals(OptionalInt.of(70), index.targetResourceIdOf(1));
        assertEquals(OptionalInt.of(70), index.targetResourceIdOf(2));
        assertTrue("目标区号不是被合掉的老区号", index.targetResourceIdOf(7).isEmpty());
        assertTrue(index.targetResourceIdOf(99).isEmpty());
    }

    @Test
    public void laterRecordWinsForTheSameOldZoneId() {
        ZoneRedirectIndex index = ZoneRedirectIndex.of(Arrays.asList(
                record("t1", 70, Arrays.asList(60), Arrays.asList(7), Arrays.asList(1)),
                record("t2", 71, Arrays.asList(70), Arrays.asList(9), Arrays.asList(1))));
        assertEquals("后出现的记录覆盖先出现的（记录按时间升序加载）",
                OptionalInt.of(71), index.targetResourceIdOf(1));
    }

    @Test
    public void chainedResourceMergeResolvesToTheFinalResource() {
        ZoneRedirectIndex index = ZoneRedirectIndex.of(Arrays.asList(
                record("t1", 70, Arrays.asList(60), Arrays.asList(7), Arrays.asList(1)),
                record("t2", 71, Arrays.asList(70), Arrays.asList(9), Arrays.asList(7))));
        assertEquals("单元 60 先并入 70、70 再并入 71，老区号 1 最终应落到 71",
                OptionalInt.of(71), index.targetResourceIdOf(1));
    }

    @Test
    public void cyclicResourceLinksDoNotHang() {
        ZoneRedirectIndex index = ZoneRedirectIndex.of(Arrays.asList(
                record("t1", 70, Arrays.asList(71), Arrays.asList(7), Arrays.asList(1)),
                record("t2", 71, Arrays.asList(70), Arrays.asList(9), Arrays.asList(7))));
        // 脏配置成环时不应死循环；结果不保证有意义，但必须返回。
        assertTrue(index.targetResourceIdOf(1).isPresent());
    }
}
