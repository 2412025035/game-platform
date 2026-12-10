package com.zyd.game.gameserver.zone.placement;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.zyd.game.gameserver.zone.config.ZoneTopologySnapshot;

/**
 * <b>P0 的静态来源</b>：把 {@code ZoneResource.NodeId} 读成「单元 → 节点」的归属快照。
 *
 * <p><b>为什么 P0 用它</b>：控制面表与租约还没接入时，也必须先有「可观测、可路由」的归属视图。
 * 静态来源不改变任何行为（没有租约、没有状态迁移），只是把现有配置换成一个统一形状，
 * 让 P1 接控制面时只换 {@link PlacementSource} 实现，不动路由与观测。
 *
 * <p><b>不另建归属表</b>：{@code ZoneResource.NodeId} 就是现有的唯一归属字段；本类只读它，
 * 不引入第二份「单元归谁」的数据。后续切主也只改这一个字段（外加按单元的租约/状态），
 * 不按用户存归属。
 *
 * <p><b>为什么版本号固定为 0</b>：静态配置没有控制面版本；写一个假的递增版本会让
 * 「版本变了」与「配置没变」混在一起。0 在观测里表示「静态/未接入」。
 *
 * <p><b>为什么 {@code NodeId=0} 标成 {@link PlacementState#UNKNOWN}</b>：0 是「还没回填」，
 * 不是真实节点。把它标成 ACTIVE 会让路由/观测以为「有主但地址是 0」，比「无主」更难查。
 *
 * <p><b>并发</b>：无状态；{@code topology} 的提供者必须线程安全（生产是
 * {@code ZoneService::getTopologySnapshot}，每次取最新快照）。
 */
public final class StaticPlacementSource implements PlacementSource {

    private final Supplier<ZoneTopologySnapshot> topology;

    private final LongSupplier clockMs;

    /**
     * @param topology 当前拓扑快照的提供者（不能返回 {@code null}；可以返回空快照）
     * @param clockMs  时钟（用例注入，生产用 {@code System::currentTimeMillis}）
     */
    public StaticPlacementSource(Supplier<ZoneTopologySnapshot> topology, LongSupplier clockMs) {
        this.topology = Objects.requireNonNull(topology, "topology");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    }

    @Override
    public String name() {
        return "static";
    }

    @Override
    public PlacementSnapshot load() {
        long now = clockMs.getAsLong();
        ZoneTopologySnapshot snapshot = topology.get();
        if (snapshot == null) {
            return PlacementSnapshot.empty(name(), now);
        }
        Map<Integer, UnitPlacement> units = new LinkedHashMap<>();
        for (Map.Entry<Integer, Integer> entry : snapshot.unitIdToNodeId().entrySet()) {
            int unitId = entry.getKey().intValue();
            int nodeId = entry.getValue() == null ? 0 : entry.getValue().intValue();
            UnitPlacement placement = nodeId <= 0
                    ? new UnitPlacement(unitId, 0, 0, PlacementState.UNKNOWN, 0L)
                    : new UnitPlacement(unitId, nodeId, 1, PlacementState.ACTIVE, Long.MAX_VALUE);
            units.put(Integer.valueOf(unitId), placement);
        }
        return new PlacementSnapshot(0L, now, name(), units);
    }
}
