package com.zyd.game.gameserver.zone.placement;

import java.util.function.LongSupplier;

import com.zyd.game.gameserver.db.runtime.Db;

/**
 * <b>{@code game_unit_lease} 的写实现</b>：只做 {@code DRAINING → FLUSHED} 的条件更新。
 *
 * <p><b>条件更新的三个谓词缺一不可</b>：
 * <ul>
 *   <li>{@code ZoneResourceId}：只动这一个单元；</li>
 *   <li>{@code OwnerEpoch}：代次已推进说明控制面已经切走，旧主的迟到上报必须失败；</li>
 *   <li>{@code State='DRAINING'}：已经 FLUSHED / FENCED 时重复上报不产生副作用（幂等）。</li>
 * </ul>
 * 返回 {@code false} 不是异常：它表示「有人先改了」或「已经上报过」，由调用方记一条日志即可。
 *
 * <p><b>并发</b>：无状态；{@link Db} 自身线程安全。
 */
public final class JdbcPlacementLeaseWriter implements PlacementLeaseWriter {

    private static final String MARK_FLUSHED =
            "UPDATE `game_unit_lease` SET `State`='FLUSHED', `UpdatedAtMs`=?"
                    + " WHERE `ZoneResourceId`=? AND `OwnerEpoch`=? AND `State`='DRAINING'";

    private final Db db;

    private final LongSupplier clockMs;

    public JdbcPlacementLeaseWriter(Db resourceDb, LongSupplier clockMs) {
        if (resourceDb == null) {
            throw new IllegalArgumentException("resourceDb 不能为 null（资源库连接由组合根给）");
        }
        this.db = resourceDb;
        this.clockMs = clockMs;
    }

    @Override
    public boolean markFlushed(int unitId, long expectedEpoch) {
        int updated = db.getMasterDbCommands().executeCommand(MARK_FLUSHED,
                new Object[] {Long.valueOf(clockMs.getAsLong()), Integer.valueOf(unitId),
                        Long.valueOf(expectedEpoch)});
        return updated > 0;
    }
}
