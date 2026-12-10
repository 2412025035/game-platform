package com.zyd.game.gameserver.zone.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import org.junit.Test;

/**
 * {@link ZoneMergeRecordDiff} 的纯逻辑：哪些合服单元会因为「合服记录变了」而被重建。
 *
 * <h2>为什么值得单独测</h2>
 * 它的唯一用途是「把静默的整单元重建变成一条可定位的告警」。判错的方向有两个，都不会报错：
 * <ul>
 *   <li>漏报（该告警没告警）→ 运维在非维护窗口插了一条记录，玩家被踢而没人知道为什么；</li>
 *   <li>误报（没变也告警）→ 每 60 秒一条 WARN，真告警被淹掉。</li>
 * </ul>
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link ZoneMergeRecordDiff#between(List, List)} 里「同主键字段变化」那一支删掉 →
 * {@link #fieldChangeReportsBothOldAndNewTargets()} 与 {@link #onlyEnableActivityChangeAlsoCounts()} 红。
 */
public class ZoneMergeRecordDiffTest {

    private static ZoneMergeRecord record(String task, int toZoneRId) {
        return record(task, toZoneRId, true);
    }

    private static ZoneMergeRecord record(String task, int toZoneRId, boolean enableActivity) {
        return new ZoneMergeRecord(task, new Date(1_700_000_000_000L), Arrays.asList(60),
                toZoneRId, Arrays.asList(7), Arrays.asList(1), enableActivity);
    }

    @Test
    public void firstLoadIsNotAChange() {
        ZoneMergeRecordDiff diff = ZoneMergeRecordDiff.between(null, Collections.singletonList(record("t1", 70)));
        assertFalse("首次加载没有旧记录可比，不应告警", diff.isChanged());
        assertTrue(diff.affectedTargetResourceIds().isEmpty());
    }

    @Test
    public void sameRecordsAreUnchanged() {
        List<ZoneMergeRecord> records = Arrays.asList(record("t1", 70), record("t2", 71));
        assertFalse(ZoneMergeRecordDiff.between(records, records).isChanged());
    }

    @Test
    public void addedRecordReportsItsTarget() {
        ZoneMergeRecordDiff diff = ZoneMergeRecordDiff.between(
                Collections.<ZoneMergeRecord>emptyList(), Collections.singletonList(record("t1", 70)));
        assertTrue(diff.isChanged());
        assertEquals(Collections.singletonList(70), diff.affectedTargetResourceIds());
    }

    @Test
    public void removedRecordReportsItsTarget() {
        ZoneMergeRecordDiff diff = ZoneMergeRecordDiff.between(
                Collections.singletonList(record("t1", 70)), Collections.<ZoneMergeRecord>emptyList());
        assertTrue(diff.isChanged());
        assertEquals(Collections.singletonList(70), diff.affectedTargetResourceIds());
    }

    @Test
    public void fieldChangeReportsBothOldAndNewTargets() {
        ZoneMergeRecordDiff diff = ZoneMergeRecordDiff.between(
                Collections.singletonList(record("t1", 70)),
                Collections.singletonList(record("t1", 71)));
        assertTrue("同主键但目标单元变了，必须算变化", diff.isChanged());
        assertEquals("旧目标与新目标都要告警（两个单元都会受影响）",
                Arrays.asList(70, 71), diff.affectedTargetResourceIds());
    }

    @Test
    public void onlyEnableActivityChangeAlsoCounts() {
        ZoneMergeRecordDiff diff = ZoneMergeRecordDiff.between(
                Collections.singletonList(record("t1", 70, true)),
                Collections.singletonList(record("t1", 70, false)));
        assertTrue("EnableActivity 变化同样会让 equals 为 false，从而触发重建，必须算变化",
                diff.isChanged());
        assertEquals(Collections.singletonList(70), diff.affectedTargetResourceIds());
    }

    @Test
    public void affectedTargetsAreSortedAndDeduplicated() {
        ZoneMergeRecordDiff diff = ZoneMergeRecordDiff.between(
                Collections.<ZoneMergeRecord>emptyList(),
                Arrays.asList(record("t1", 72), record("t2", 70), record("t3", 72)));
        assertEquals("去重 + 升序", Arrays.asList(70, 72), diff.affectedTargetResourceIds());
    }
}
