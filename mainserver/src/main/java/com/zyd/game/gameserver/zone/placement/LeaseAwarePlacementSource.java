package com.zyd.game.gameserver.zone.placement;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.zone.config.ZoneTopologySnapshot;
import com.zyd.game.jdbc.DataAccessException;

/**
 * <b>归属来源：{@code ZoneUnit.NodeId}（意图）+ {@code game_unit_lease}（运行期状态/代次）</b>。
 *
 * <p><b>归属仍然按「服」（合服单元）决定，不按用户</b>：本类只产出「单元 → 归属」，
 * {@code userId} 只在运行时反查单元。表里没有用户行，也不应该有。
 *
 * <p><b>没有租约行的单元按静态归属处理</b>（{@code ZoneUnit.NodeId}，ACTIVE / epoch=1 / 无租约）。
 * 因此本表可以<b>逐步接入</b>：先建表不写行，行为与接入前完全一致；控制面开始写行后，
 * 登录闸/写闸才真正看到 DRAINING/FENCED。
 *
 * <p><b>表不存在不是错误</b>：{@code game_unit_lease} 还没建时回落到静态归属，只打一条 INFO；
 * 其它读失败（连接断了、权限不对）<b>要抛</b>，由 {@link PlacementRuntime} 保留上一份并计数 ——
 * 把「库连不上」折成「全部静态归属」会让观测看不到故障。
 *
 * <p><b>并发</b>：无状态（只读）；{@code topology} / {@code leaseReader} 必须线程安全。
 */
public final class LeaseAwarePlacementSource implements PlacementSource {

    private final Supplier<ZoneTopologySnapshot> topology;

    private final PlacementLeaseReader leaseReader;

    private final LongSupplier clockMs;

    private final AtomicBoolean missingTableLogged = new AtomicBoolean();

    /** 生产构造：租约从资源库的 {@code game_unit_lease} 读。 */
    public LeaseAwarePlacementSource(Supplier<ZoneTopologySnapshot> topology, Db resourceDb, LongSupplier clockMs) {
        this(topology, new DbPlacementLeaseReader(resourceDb), clockMs);
    }

    /** 用例入口：注入租约读口。 */
    LeaseAwarePlacementSource(Supplier<ZoneTopologySnapshot> topology, PlacementLeaseReader leaseReader,
                              LongSupplier clockMs) {
        this.topology = Objects.requireNonNull(topology, "topology");
        this.leaseReader = Objects.requireNonNull(leaseReader, "leaseReader");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    }

    @Override
    public String name() {
        return "resource-lease";
    }

    @Override
    public PlacementSnapshot load() {
        long now = clockMs.getAsLong();
        ZoneTopologySnapshot snapshot = topology.get();
        if (snapshot == null) {
            return PlacementSnapshot.empty(name(), now);
        }
        Map<Integer, PlacementLeaseReader.LeaseRow> leases = loadLeases();
        Map<Integer, UnitPlacement> units = new LinkedHashMap<>();
        for (Map.Entry<Integer, Integer> entry : snapshot.unitIdToNodeId().entrySet()) {
            int unitId = entry.getKey().intValue();
            int staticOwner = entry.getValue() == null ? 0 : entry.getValue().intValue();
            PlacementLeaseReader.LeaseRow lease = leases.get(Integer.valueOf(unitId));
            if (lease != null) {
                if (lease.ownerNodeId() <= 0) {
                    // 坏行防御：无主不能带 ACTIVE/DRAINING（UnitPlacement 会拒绝），折成 UNKNOWN。
                    units.put(Integer.valueOf(unitId), new UnitPlacement(unitId, 0, lease.ownerEpoch(),
                            PlacementState.UNKNOWN, lease.leaseExpireAtMs()));
                } else {
                    units.put(Integer.valueOf(unitId), new UnitPlacement(unitId, lease.ownerNodeId(),
                            lease.ownerEpoch(), lease.state(), lease.leaseExpireAtMs()));
                }
            } else if (staticOwner > 0) {
                units.put(Integer.valueOf(unitId),
                        new UnitPlacement(unitId, staticOwner, 1L, PlacementState.ACTIVE, Long.MAX_VALUE));
            } else {
                units.put(Integer.valueOf(unitId),
                        new UnitPlacement(unitId, 0, 0L, PlacementState.UNKNOWN, 0L));
            }
        }
        // 动态模式：表存在且已写入至少一行（控制面已接管归属）。
        // 表不存在 / 零行 = 未接入，保持静态口径（UNKNOWN→放行），可独立回滚到 M0。
        return new PlacementSnapshot(0L, now, name(), !leases.isEmpty(), units);
    }

    private Map<Integer, PlacementLeaseReader.LeaseRow> loadLeases() {
        try {
            return leaseReader.loadAll();
        } catch (RuntimeException e) {
            if (!isMissingTable(e)) {
                throw e;
            }
            if (missingTableLogged.compareAndSet(false, true)) {
                MainLogger.defaultLog.info("<LeaseAwarePlacementSource> game_unit_lease 不存在，"
                        + "按 ZoneUnit.NodeId 静态归属（建表后可逐步接入；这不是错误）");
            }
            return Map.of();
        }
    }

    /**
     * 是否只是「表还没建」。
     *
     * <p>兼容两种包装：{@code JdbcDb} 把 {@link SQLException} 包进 {@code IllegalStateException}；
     * 数据层也可能直接抛 {@link DataAccessException}。所以这里走完整 cause 链，
     * 不能只看最外层 —— 只看最外层会把「表不存在」当成「库挂了」，让静态归属永远起不来。
     */
    static boolean isMissingTable(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof SQLException sqlException) {
                if ("42S02".equals(sqlException.getSQLState()) || mentionsMissingTable(sqlException.getMessage())) {
                    return true;
                }
            }
            if (current instanceof DataAccessException dataAccessException
                    && "42S02".equals(dataAccessException.sqlState())) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean mentionsMissingTable(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("doesn't exist")
                || lower.contains("does not exist")
                || lower.contains("unknown table")
                || message.contains("不存在");
    }
}
