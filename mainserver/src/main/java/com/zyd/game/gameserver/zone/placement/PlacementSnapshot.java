package com.zyd.game.gameserver.zone.placement;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * <b>某一轮加载得到的全量单元归属快照</b>：不可变、带来源与加载时刻。
 *
 * <p><b>为什么整份替换而不是原地更新</b>：读方（路由、观测、后续的登录/写闸）在任意时刻读，
 * 原地改会看到「一半新一半旧」的组合。整份替换保证读到的要么是上一轮、要么是这一轮。
 *
 * <p><b>为什么带 {@code source} 与 {@code loadedAtMs}</b>：排查时第一个要回答的问题是
 * 「这份归属是哪来的、多久没刷新了」。P0 的来源是静态拓扑（{@code static}），
 * P1 接入控制面后会变成 {@code jdbc} 之类的名字。
 *
 * <p><b>快照按「服」（合服单元）一行，不按用户</b>：{@code userId} 只在路由/闸门里
 * 反查单元时使用；本快照里没有、也不应该有「用户 → 归属」的条目。
 *
 * <p><b>为什么 {@code version} 允许为 0</b>：静态来源没有控制面版本号；0 表示「没有版本」，
 * 不是「版本 0 的发布」。观测里会原样打印，避免把 0 读成一次真实发布。
 *
 * <p><b>并发</b>：构造后只读，可跨线程共享。
 *
 * @param version    控制面版本号；{@code 0} = 静态来源/未接入
 * @param loadedAtMs 加载完成时刻（毫秒）；{@code 0} = 还没加载
 * @param source     来源名（例如 {@code static}）；不能为空
 * @param dynamicMode 是否已启用租约表（{@code game_unit_lease} 表存在且至少有一行）：
 *                    动态模式下缺失归属/UNKNOWN 必须 fail-closed（{@code NOT_OWNER}），
 *                    静态模式维持 {@code UNKNOWN→放行} 的接入前行为
 * @param units      单元 id → 归属；不可变、按 unitId 升序
 */
public record PlacementSnapshot(long version, long loadedAtMs, String source, boolean dynamicMode,
                                Map<Integer, UnitPlacement> units) {

    /** 兼容旧调用：未显式声明动态模式时按静态口径（{@code dynamicMode=false}）。 */
    public PlacementSnapshot(long version, long loadedAtMs, String source, Map<Integer, UnitPlacement> units) {
        this(version, loadedAtMs, source, false, units);
    }

    public PlacementSnapshot {
        if (version < 0) {
            throw new IllegalArgumentException("version 不能为负：" + version);
        }
        if (loadedAtMs < 0) {
            throw new IllegalArgumentException("loadedAtMs 不能为负：" + loadedAtMs);
        }
        if (source == null || source.isBlank()) {
            throw new IllegalArgumentException("source 不能为空（观测要能回答「这份归属是哪来的」）");
        }
        Objects.requireNonNull(units, "units");
        List<Map.Entry<Integer, UnitPlacement>> sorted = new ArrayList<>(units.entrySet());
        sorted.sort((a, b) -> Integer.compare(a.getKey(), b.getKey()));
        Map<Integer, UnitPlacement> copy = new LinkedHashMap<>(sorted.size());
        for (Map.Entry<Integer, UnitPlacement> entry : sorted) {
            Integer unitId = entry.getKey();
            UnitPlacement placement = entry.getValue();
            if (unitId == null || placement == null) {
                throw new IllegalArgumentException("units 不允许 null 键/值（source=" + source + "）");
            }
            if (unitId != placement.unitId()) {
                throw new IllegalArgumentException("units 的键与 UnitPlacement.unitId 不一致：key="
                        + unitId + " placement.unitId=" + placement.unitId());
            }
            copy.put(unitId, placement);
        }
        units = Collections.unmodifiableMap(copy);
    }

    /** 空快照：还没加载到任何归属（不是「没有任何单元」）；静态口径（不 fail-closed）。 */
    public static PlacementSnapshot empty(String source, long loadedAtMs) {
        return new PlacementSnapshot(0, loadedAtMs, source, false, Map.of());
    }

    /** 某个单元的归属；没有该单元时为空。 */
    public Optional<UnitPlacement> placementOf(int unitId) {
        return Optional.ofNullable(units.get(Integer.valueOf(unitId)));
    }

    /** 某个节点当前持有的单元（按 unitId 升序）。 */
    public List<UnitPlacement> unitsOf(int nodeId) {
        List<UnitPlacement> result = new ArrayList<>();
        for (UnitPlacement placement : units.values()) {
            if (placement.ownerNodeId() == nodeId) {
                result.add(placement);
            }
        }
        return Collections.unmodifiableList(result);
    }

    public int unitCount() {
        return units.size();
    }

    /** 各状态的数量；<b>五个状态都出现</b>（含 0），便于观测输出稳定对齐。 */
    public Map<PlacementState, Integer> stateCounts() {
        Map<PlacementState, Integer> counts = new EnumMap<>(PlacementState.class);
        for (PlacementState state : PlacementState.values()) {
            counts.put(state, 0);
        }
        for (UnitPlacement placement : units.values()) {
            counts.merge(placement.state(), 1, Integer::sum);
        }
        return Collections.unmodifiableMap(counts);
    }
}
