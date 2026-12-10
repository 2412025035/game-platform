package com.zyd.game.gameserver.zone.config;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * <b>两次加载之间合服记录的变化</b>：回答「这一轮热更里合服记录变了没有、影响了哪些单元」。
 *
 * <p><b>为什么需要它</b>：合服记录变化<b>不再</b>触发重建（2026-12-01 起热更分级：
 * {@link ZoneResourceConfig#isStructurallyConsistent(ZoneResourceConfig)} 不比合服记录），
 * 所以它现在的作用是两件事：
 * <ul>
 *   <li><b>可定位的告警</b>：真实合服的准备工作（改 {@code ZoneResourceId} / {@code IsUsing}）会重建单元，
 *       日志里只有「配置变了、重建」看不出原因；这条 WARN 把「有人动了合服记录」摆到台面上；</li>
 *   <li><b>回调活动模块</b>：{@code onMergeRecordsChanged} 让活动决定「忽略 / 新开实例 / 延长」，
 *       不必再靠 {@code getLatestMergeDateTime()} 反推「是不是刚合过服」。</li>
 * </ul>
 *
 * <p><b>判据</b>：按合服表的主键 {@code TaskIdentifier} 对齐，比较「新增 / 删除 / 字段变化」，
 * 取受影响记录的 {@code toZoneRId}（目标单元）。只改 {@code EnableActivity} 也算变化。
 *
 * <p><b>首次加载不算变化</b>：那时没有「旧记录」可比，而且本来就在创建对象。
 *
 * <p><b>并发</b>：不可变；{@link #between(List, List)} 纯函数，可被任意线程调用。
 */
public final class ZoneMergeRecordDiff {

    private static final ZoneMergeRecordDiff UNCHANGED =
            new ZoneMergeRecordDiff(false, Collections.<Integer>emptyList());

    private final boolean changed;

    /** 受影响的合服单元 id（升序、去重）。 */
    private final List<Integer> affectedTargetResourceIds;

    private ZoneMergeRecordDiff(boolean changed, List<Integer> affectedTargetResourceIds) {
        this.changed = changed;
        this.affectedTargetResourceIds = affectedTargetResourceIds;
    }

    /** 没有变化（或首次加载）。 */
    public static ZoneMergeRecordDiff unchanged() {
        return UNCHANGED;
    }

    /**
     * 计算两次合服记录之间的变化。
     *
     * @param previous 上一轮加载到的记录；{@code null} 表示首次加载（按「没有变化」处理）
     * @param current  本轮加载到的记录（{@code null} 视为空）
     * @return 变化结论
     */
    public static ZoneMergeRecordDiff between(List<ZoneMergeRecord> previous, List<ZoneMergeRecord> current) {
        if (previous == null) {
            return UNCHANGED;
        }
        Map<String, ZoneMergeRecord> before = indexByTask(previous);
        Map<String, ZoneMergeRecord> after = indexByTask(current);
        boolean changed = false;
        Set<Integer> affected = new TreeSet<Integer>();
        for (Map.Entry<String, ZoneMergeRecord> entry : after.entrySet()) {
            ZoneMergeRecord oldOne = before.get(entry.getKey());
            ZoneMergeRecord newOne = entry.getValue();
            if (oldOne == null) {
                changed = true;
                affected.add(Integer.valueOf(newOne.toZoneRId));
            } else if (!oldOne.equals(newOne)) {
                changed = true;
                affected.add(Integer.valueOf(oldOne.toZoneRId));
                affected.add(Integer.valueOf(newOne.toZoneRId));
            }
        }
        for (Map.Entry<String, ZoneMergeRecord> entry : before.entrySet()) {
            if (!after.containsKey(entry.getKey())) {
                changed = true;
                affected.add(Integer.valueOf(entry.getValue().toZoneRId));
            }
        }
        if (!changed) {
            return UNCHANGED;
        }
        return new ZoneMergeRecordDiff(true, List.copyOf(affected));
    }

    private static Map<String, ZoneMergeRecord> indexByTask(List<ZoneMergeRecord> records) {
        Map<String, ZoneMergeRecord> result = new HashMap<String, ZoneMergeRecord>();
        if (records == null) {
            return result;
        }
        for (ZoneMergeRecord record : records) {
            if (record == null) {
                continue;
            }
            // 主键是 TaskIdentifier（表上也是 PK）；为空时用空串兜底，避免 NPE。
            String key = record.taskIdentifier == null ? "" : record.taskIdentifier;
            result.put(key, record);
        }
        return result;
    }

    /** 是否有变化。 */
    public boolean isChanged() {
        return changed;
    }

    /** 受影响的合服单元 id（升序、去重）；没有变化时为空。 */
    public List<Integer> affectedTargetResourceIds() {
        return affectedTargetResourceIds;
    }

    @Override
    public String toString() {
        return "ZoneMergeRecordDiff[changed=" + changed
                + ", affectedTargetResourceIds=" + affectedTargetResourceIds + ']';
    }
}
