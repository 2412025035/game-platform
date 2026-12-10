package com.zyd.game.gameserver.zone.placement;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import com.zyd.game.gameserver.db.runtime.Db;

/**
 * <b>{@code game_unit_lease} 的 JDBC 读实现</b>：一行一个合服单元。
 *
 * <p><b>为什么用资源库的 {@link Db} 而不是新建连接池</b>：表就建在资源库里
 * （{@code 06-resource.schema.sql}），与 {@code ZoneResource} 同库；复用现有连接即可，
 * 不需要为一张小表再开一个池。
 *
 * <p><b>坏行不炸整批</b>：未知 {@code State}、{@code OwnerNodeId<=0} 都折成
 * {@link PlacementState#UNKNOWN}（无主/无结论），而不是抛异常 —— 一行配错不该让整份归属
 * 快照加载失败、把路由全部打回静态口径。真正读不到表时仍然抛，由上层决定回落。
 *
 * <p><b>并发</b>：无状态；{@link Db} 自身线程安全。
 */
final class DbPlacementLeaseReader implements PlacementLeaseReader {

    private static final String SELECT_ALL =
            "SELECT ZoneResourceId,OwnerNodeId,OwnerEpoch,State,LeaseExpireAtMs FROM `game_unit_lease`";

    private final Db db;

    DbPlacementLeaseReader(Db db) {
        if (db == null) {
            throw new IllegalArgumentException("db 不能为 null（资源库连接由组合根给）");
        }
        this.db = db;
    }

    @Override
    public Map<Integer, LeaseRow> loadAll() {
        Map<Integer, LeaseRow> result = new LinkedHashMap<>();
        db.getMasterDbCommands().executeQuery(SELECT_ALL, resultSet -> result.put(
                Integer.valueOf(resultSet.getInt("ZoneResourceId")),
                toRow(resultSet)));
        return result;
    }

    private static LeaseRow toRow(ResultSet resultSet) throws SQLException {
        int unitId = resultSet.getInt("ZoneResourceId");
        int ownerNodeId = resultSet.getInt("OwnerNodeId");
        long ownerEpoch = Math.max(0L, resultSet.getLong("OwnerEpoch"));
        PlacementState state = parseState(resultSet.getString("State"));
        long leaseExpireAtMs = resultSet.getLong("LeaseExpireAtMs");
        if (ownerNodeId <= 0) {
            // 无主：不论表里写的是什么状态，都不能当成「有人持有」。
            state = PlacementState.UNKNOWN;
        }
        if (leaseExpireAtMs <= 0L) {
            // 0 = 不设租约（静态归属的常见值）；真正到期的租约由控制面写具体时刻。
            leaseExpireAtMs = Long.MAX_VALUE;
        }
        return new LeaseRow(unitId, Math.max(0, ownerNodeId), ownerEpoch, state, leaseExpireAtMs);
    }

    private static PlacementState parseState(String text) {
        if (text == null || text.isBlank()) {
            return PlacementState.UNKNOWN;
        }
        try {
            return PlacementState.valueOf(text.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            return PlacementState.UNKNOWN;
        }
    }
}
