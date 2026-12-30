package com.zyd.game.loginserver.zone;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.SqlExecutor;
import com.zyd.game.misc.warzone.lease.UnitLeaseState;
import com.zyd.game.misc.warzone.lease.UnitRoute;
import com.zyd.game.misc.warzone.lease.UnitRouteSnapshot;

import javax.sql.DataSource;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * {@link ControlPlaneRouteStore} 的 JDBC 实现：读取 {@code game_unit_lease} 与
 * {@code control_plane_unit_route} 的合并快照。
 *
 * <p>合并口径：{@code OwnerNodeId / OwnerEpoch / State} 以 {@code game_unit_lease} 为准，
 * 路由字段来自 {@code control_plane_unit_route}（控制面同事务维护）。任一租约行缺路由行、
 * 两表行数不一致、或字段非法，一律抛错（fail-closed）。
 */
public final class JdbcControlPlaneRouteStore implements ControlPlaneRouteStore {

    static final String SELECT_SNAPSHOT =
            "SELECT l.ZoneUnitId AS ZoneUnitId, l.OwnerNodeId AS OwnerNodeId, l.OwnerEpoch AS OwnerEpoch,"
                    + " l.State AS State, r.ZoneUnitId AS RouteZoneUnitId,"
                    + " r.ReleaseGroup AS ReleaseGroup, r.PeerHostPort AS PeerHostPort,"
                    + " r.Held AS Held, r.MinClientAsset AS MinClientAsset,"
                    + " r.MinClientVersion AS MinClientVersion, r.RouteVersion AS RouteVersion,"
                    + " r.TtlMs AS TtlMs, r.UpdatedAtMs AS UpdatedAtMs"
                    + " FROM `game_unit_lease` l LEFT JOIN `control_plane_unit_route` r"
                    + " ON r.ZoneUnitId = l.ZoneUnitId ORDER BY l.ZoneUnitId";

    static final String COUNT_ROUTE_ROWS = "SELECT COUNT(*) FROM `control_plane_unit_route`";

    private final SqlExecutor db;

    public JdbcControlPlaneRouteStore(DataSource dataSource) {
        this(new Jdbc(Objects.requireNonNull(dataSource, "dataSource")));
    }

    public JdbcControlPlaneRouteStore(SqlExecutor db) {
        this.db = Objects.requireNonNull(db, "db");
    }

    @Override
    public UnitRouteSnapshot load(long loadedAtMs) {
        List<Row> rows = db.query(SELECT_SNAPSHOT, rs -> new Row(
                rs.getInt("ZoneUnitId"),
                rs.getInt("OwnerNodeId"),
                rs.getLong("OwnerEpoch"),
                rs.getString("State"),
                rs.getInt("RouteZoneUnitId"),
                rs.getString("ReleaseGroup"),
                rs.getString("PeerHostPort"),
                rs.getInt("Held") != 0,
                rs.getString("MinClientAsset"),
                rs.getString("MinClientVersion"),
                rs.getLong("RouteVersion"),
                rs.getLong("TtlMs"),
                rs.getLong("UpdatedAtMs")));
        if (rows.isEmpty()) {
            throw new IllegalStateException("game_unit_lease / control_plane_unit_route 没有行："
                    + "动态路由快照未就绪（不存在静态目录回落）");
        }
        Map<Integer, UnitRoute> units = new LinkedHashMap<>();
        long maxVersion = 0L;
        long minTtl = Long.MAX_VALUE;
        for (Row row : rows) {
            if (row.routeZoneUnitId <= 0) {
                throw new IllegalStateException("单元 " + row.zoneUnitId
                        + " 缺少 control_plane_unit_route 行（路由快照不完整，必须由控制面同事务签发）");
            }
            UnitRoute route = new UnitRoute(row.zoneUnitId, row.ownerNodeId, row.ownerEpoch,
                    UnitLeaseState.parse(row.state), row.releaseGroup, row.peerHostPort, row.held,
                    row.minClientAsset, row.minClientVersion, row.routeVersion, row.ttlMs, row.updatedAtMs);
            units.put(Integer.valueOf(route.zoneUnitId()), route);
            maxVersion = Math.max(maxVersion, route.routeVersion());
            minTtl = Math.min(minTtl, route.ttlMs());
        }
        long routeRows = db.queryLong(COUNT_ROUTE_ROWS).orElse(0L);
        if (routeRows != units.size()) {
            throw new IllegalStateException("control_plane_unit_route 行数(" + routeRows
                    + ")与 game_unit_lease 行数(" + units.size() + ")不一致：路由快照不可信");
        }
        return new UnitRouteSnapshot(maxVersion, loadedAtMs, minTtl, units);
    }

    private record Row(int zoneUnitId, int ownerNodeId, long ownerEpoch, String state,
                       int routeZoneUnitId, String releaseGroup, String peerHostPort, boolean held,
                       String minClientAsset, String minClientVersion, long routeVersion,
                       long ttlMs, long updatedAtMs) {
    }
}
