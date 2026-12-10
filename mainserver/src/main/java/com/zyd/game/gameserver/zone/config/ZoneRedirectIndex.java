package com.zyd.game.gameserver.zone.config;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;

/**
 * <b>合服重定向索引</b>：把「已经被合掉的老区号」映射到「目标合服单元 id」。
 *
 * <p><b>它解决什么问题</b>：合服之后老区服行会变成 {@code IsUsing=0} 而不再加载，
 * 客户端若还缓存着老 {@code zoneId} 来登录，{@code getZone} 返回 {@code null}，登录直接回
 * {@code PARAM_ERROR(101)} —— 报错与「区服不存在」完全一样，玩家无法自助恢复。
 * 有了本索引，登录可以先问「这个老区号并到哪个单元了」，再在本进程上找该单元里活着的区服。
 *
 * <p><b>为什么用「老区号 → 单元 id」而不是「老区号 → 新区号」</b>：新区号取决于
 * 「这个进程上该单元里哪个区服活着」，那是运行期状态，配置层不知道。配置层只回答
 * 「并到哪个单元」，落到哪个具体区由调用方按本地运行期对象决定。
 *
 * <p><b>多级合服（A→B、B→C）</b>：合服记录按 {@code RecordDateTime} 升序加载，同一老区号
 * 后出现的记录覆盖先出现的；同时按 {@code fromZoneRIdList → toZoneRId} 记录单元级跳转，
 * 解析时沿单元链走到最终单元。这样 A 最终落到 C，而不是停在中间态的 B。
 *
 * <p><b>不可变</b>：构造后只读，可被任意线程共享。热更时整体替换实例（不原地改），
 * 读到的要么是旧索引、要么是新索引，不会「半新半旧」。
 *
 * <p><b>并发</b>：不可变；{@link #targetResourceIdOf(int)} 无锁。
 */
public final class ZoneRedirectIndex {

    private static final ZoneRedirectIndex EMPTY =
            new ZoneRedirectIndex(Collections.<Integer, Integer>emptyMap(),
                    Collections.<Integer, Integer>emptyMap());

    /** 老区号 → 目标单元 id（合服记录里的 {@code FromZoneIds → ToZoneRId}）。 */
    private final Map<Integer, Integer> oldZoneIdToResourceId;

    /** 单元 id → 目标单元 id（合服记录里的 {@code FromZoneRIds → ToZoneRId}），用于多级合服。 */
    private final Map<Integer, Integer> resourceIdToResourceId;

    private ZoneRedirectIndex(Map<Integer, Integer> oldZoneIdToResourceId,
                              Map<Integer, Integer> resourceIdToResourceId) {
        this.oldZoneIdToResourceId = oldZoneIdToResourceId;
        this.resourceIdToResourceId = resourceIdToResourceId;
    }

    /** 空索引（没有任何合服记录）。 */
    public static ZoneRedirectIndex empty() {
        return EMPTY;
    }

    /**
     * 从全量合服记录建索引。
     *
     * @param mergeRecords 全量合服记录（按 {@code RecordDateTime} 升序；{@code null} / 空视为没有合服）
     * @return 不可变索引；没有可用记录时返回 {@link #empty()}
     */
    public static ZoneRedirectIndex of(List<ZoneMergeRecord> mergeRecords) {
        if (mergeRecords == null || mergeRecords.isEmpty()) {
            return EMPTY;
        }
        Map<Integer, Integer> zoneMap = new HashMap<Integer, Integer>();
        Map<Integer, Integer> resourceMap = new HashMap<Integer, Integer>();
        for (ZoneMergeRecord record : mergeRecords) {
            if (record == null) {
                continue;
            }
            // 升序遍历，后出现的记录覆盖先出现的：同一区号被合多次时以最后一次为准。
            for (Integer oldZoneId : record.fromZoneIdList) {
                if (oldZoneId != null) {
                    zoneMap.put(oldZoneId, record.toZoneRId);
                }
            }
            for (Integer oldResourceId : record.fromZoneRIdList) {
                if (oldResourceId != null) {
                    resourceMap.put(oldResourceId, record.toZoneRId);
                }
            }
        }
        if (zoneMap.isEmpty()) {
            return EMPTY;
        }
        return new ZoneRedirectIndex(Collections.unmodifiableMap(zoneMap),
                Collections.unmodifiableMap(resourceMap));
    }

    /**
     * 老区号对应的最终目标单元 id。
     *
     * @param oldZoneId 客户端上报的区号（可能是已合掉的老区号）
     * @return 目标单元 id；该区号不是「被合掉的区号」时为空
     */
    public OptionalInt targetResourceIdOf(int oldZoneId) {
        Integer resourceId = oldZoneIdToResourceId.get(Integer.valueOf(oldZoneId));
        if (resourceId == null) {
            return OptionalInt.empty();
        }
        // 沿单元链走到最终单元；上限取 map 大小 + 1，防止脏配置里出现环时死循环。
        int guard = resourceIdToResourceId.size() + 1;
        while (guard-- > 0) {
            Integer next = resourceIdToResourceId.get(resourceId);
            if (next == null) {
                break;
            }
            resourceId = next;
        }
        return OptionalInt.of(resourceId.intValue());
    }

    /** 索引里的老区号数量（诊断用）。 */
    public int size() {
        return oldZoneIdToResourceId.size();
    }

    @Override
    public String toString() {
        return "ZoneRedirectIndex[oldZoneIds=" + oldZoneIdToResourceId.size()
                + ", resourceLinks=" + resourceIdToResourceId.size() + ']';
    }
}
