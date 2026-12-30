package com.zyd.game.loginserver.zone;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.misc.warzone.lease.UnitRoute;
import com.zyd.game.misc.warzone.lease.UnitRouteSnapshot;
import com.zyd.game.misc.zone.ZoneDefinition;
import com.zyd.game.misc.zone.ZoneDirectoryException;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneStatus;
import com.zyd.game.misc.zone.ZoneUnitDefinition;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 从资源库读取区服目录（{@code zoneconfig} + {@code zonemergerecord} + {@code nodeconfig}）
 * 并叠加控制面版本化路由快照（{@code game_unit_lease} + {@code control_plane_unit_route}）。
 *
 * <p><b>M2 终态</b>：不再读取静态归属源（{@code zoneunit.NodeId → nodeconfig.PeerHostPort}）；
 * {@code nodeconfig.TcpHostPort} 只用于按动态 owner 节点生成展示地址。路由 peer、进程组、
 * 门槛与可用性全部来自控制面快照；快照超 TTL / 缺行 / HELD / 非 ACTIVE 一律 fail-closed，
 * 不回落任何静态 peer。
 *
 * <p><b>合服老区</b>：{@code zonemergerecord} 只负责把老区号与单元链解析到最终目标
 * {@code zoneUnitId}；覆盖层作用在解析后的目标单元上，因此合服老区自动继承新组路由。
 *
 * <p><b>并发</b>：无状态（只持 {@link Jdbc} 与路由读口），可多线程共享。
 */
public class ResourceZoneLoader {

    private static final String SQL_ZONES =
            "SELECT ZoneId, Name, ZoneUnitId, OpenDateTime, IsUsing, Tags, "
                    + "NULLIF(RunStartDateTime, '0000-00-00 00:00:00') AS RunStartDateTime, "
                    + "NULLIF(RunEndDateTime, '0000-00-00 00:00:00') AS RunEndDateTime "
                    + "FROM zoneconfig ORDER BY ZoneId";

    private static final String SQL_NODES =
            "SELECT NodeId, TcpHostPort FROM nodeconfig ORDER BY NodeId";

    private static final String SQL_MERGES =
            "SELECT FromZoneRIds, ToZoneRId, FromZoneIds FROM zonemergerecord ORDER BY RecordDateTime ASC";

    private static final String SQL_REGISTER_FULL =
            "SELECT z.ZoneId, z.EnableLimitRegister, z.MaxRegisterCount, COALESCE(c.RegisterCount, 0) "
                    + "FROM zoneconfig z LEFT JOIN zone_register_counter c ON c.ZoneUnitId = z.ZoneUnitId";

    private final Jdbc jdbc;

    private final ControlPlaneRouteStore routeStore;

    /**
     * @param dataSource 资源库连接
     * @param routeStore 控制面路由快照读取口（不得为空；不存在静态模式）
     */
    public ResourceZoneLoader(DataSource dataSource, ControlPlaneRouteStore routeStore) {
        Objects.requireNonNull(dataSource, "dataSource");
        this.jdbc = new Jdbc(dataSource);
        this.routeStore = Objects.requireNonNull(routeStore, "routeStore");
    }

    private static RegisterRow mapRegister(ResultSet rs) throws SQLException {
        return new RegisterRow(rs.getInt(1), rs.getInt(2) > 0, rs.getInt(3), rs.getLong(4));
    }

    /**
     * 目录版本 = 内容哈希（内容不变 → 版本不变），只用于校验与排错。
     */
    private static long contentVersion(List<ZoneDefinition> zones, List<ZoneUnitDefinition> resources) {
        StringBuilder text = new StringBuilder(256);
        for (ZoneDefinition zone : zones) {
            text.append(zone.zoneId()).append('|').append(zone.resourceId()).append('|')
                    .append(zone.openTimeMs()).append('|').append(zone.status().name()).append('\n');
        }
        for (ZoneUnitDefinition resource : resources) {
            text.append('r').append(resource.resourceId()).append('|')
                    .append(resource.zoneIds()).append('\n');
        }
        long hash = 1125899906842597L;
        for (int i = 0; i < text.length(); i++) {
            hash = 31 * hash + text.charAt(i);
        }
        long value = hash & Long.MAX_VALUE;
        return value == 0L ? 1L : value;
    }

    private static ZoneStatus statusOf(boolean isUsing, Long runStartMs, Long runEndMs, long nowMs) {
        if (!isUsing) {
            return ZoneStatus.CLOSED;
        }
        if (runStartMs != null && nowMs < runStartMs.longValue()) {
            return ZoneStatus.CLOSED;
        }
        if (runEndMs != null && nowMs >= runEndMs.longValue()) {
            return ZoneStatus.CLOSED;
        }
        return ZoneStatus.OPEN;
    }

    private static LoginProperties.Zone toZone(ZoneDefinition zone, String hostPort, String peer,
                                               String tag) {
        String address = trimToEmpty(hostPort);
        boolean open = zone.status() == ZoneStatus.OPEN && !address.isBlank();
        return new LoginProperties.Zone(zone.zoneId(), zone.resourceId(), zone.name(),
                address, open, trimToEmpty(peer), trimToEmpty(tag));
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private static ZoneRow mapZone(ResultSet rs) throws SQLException {
        return new ZoneRow(
                rs.getInt("ZoneId"),
                rs.getString("Name"),
                rs.getInt("ZoneUnitId"),
                millisOrZero(rs.getTimestamp("OpenDateTime")),
                rs.getInt("IsUsing") > 0,
                millisOrNull(rs.getTimestamp("RunStartDateTime")),
                millisOrNull(rs.getTimestamp("RunEndDateTime")),
                rs.getString("Tags"));
    }

    private static NodeRow mapNode(ResultSet rs) throws SQLException {
        return new NodeRow(rs.getInt("NodeId"), rs.getString("TcpHostPort"));
    }

    private static MergeRouteIndex.Merge mapMerge(ResultSet rs) throws SQLException {
        return new MergeRouteIndex.Merge(splitIds(rs.getString("FromZoneRIds")), rs.getInt("ToZoneRId"),
                splitIds(rs.getString("FromZoneIds")));
    }

    /**
     * 与 mainserver 的合服记录解析一致：空项和脏数字跳过，不让一条脏记录拖垮整个目录。
     */
    private static List<Integer> splitIds(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<Integer> result = new ArrayList<>();
        for (String part : text.split(",")) {
            try {
                result.add(Integer.valueOf(part.trim()));
            } catch (NumberFormatException ignored) {
                // 与 ZoneLoader#splitToIntList 相同：跳过非法项。
            }
        }
        return List.copyOf(result);
    }

    private static long millisOrZero(java.sql.Timestamp timestamp) {
        return timestamp == null ? 0L : timestamp.getTime();
    }

    private static Long millisOrNull(java.sql.Timestamp timestamp) {
        return timestamp == null ? null : Long.valueOf(timestamp.getTime());
    }

    /**
     * 读一次资源库并合成展示目录 + 控制面路由快照。
     *
     * @param nowMs 判定开服/关服与快照 TTL 的时间基准
     * @return 按 zoneId 升序的区服与完整路由
     * @throws ZoneDirectoryException 目录为空或违反不变量
     */
    public List<LoginProperties.Zone> load(long nowMs) {
        return loadSnapshot(nowMs).zones();
    }

    /**
     * 同时读取展示目录与控制面路由快照；二者共用同一时点，避免 /zones 与 /choose 不一致。
     */
    public LoadedZones loadSnapshot(long nowMs) {
        List<ZoneRow> zoneRows = jdbc.query(SQL_ZONES, ResourceZoneLoader::mapZone);
        if (zoneRows.isEmpty()) {
            throw new ZoneDirectoryException("资源库 zoneconfig 里一个区服都没有："
                    + "先确认连的是哪个库、表是否被清空");
        }
        Map<Integer, String> tcpByNode = new LinkedHashMap<>();
        for (NodeRow row : jdbc.query(SQL_NODES, ResourceZoneLoader::mapNode)) {
            tcpByNode.put(Integer.valueOf(row.nodeId()), trimToEmpty(row.tcpHostPort()));
        }
        List<MergeRouteIndex.Merge> merges = loadMergeRows();

        List<ZoneDefinition> zones = new ArrayList<>(zoneRows.size());
        for (ZoneRow row : zoneRows) {
            zones.add(new ZoneDefinition(row.zoneId(), row.name(), row.openTimeMs(),
                    statusOf(row.isUsing(), row.runStartMs(), row.runEndMs(), nowMs),
                    row.resourceId(), null));
        }
        Map<Integer, List<Integer>> zoneIdsByResource = new LinkedHashMap<>();
        for (ZoneDefinition zone : zones) {
            zoneIdsByResource.computeIfAbsent(zone.resourceId(), key -> new ArrayList<>()).add(zone.zoneId());
        }
        List<ZoneUnitDefinition> resources = new ArrayList<>(zoneIdsByResource.size());
        for (Map.Entry<Integer, List<Integer>> entry : zoneIdsByResource.entrySet()) {
            resources.add(new ZoneUnitDefinition(entry.getKey(), entry.getValue()));
        }
        // 构造即校验：不变量在这里生效（重复 zoneId、单元引用不存在的服等）。
        new ZoneDirectorySnapshot(contentVersion(zones, resources), nowMs, zones, resources);

        UnitRouteSnapshot routing = routeStore.load(nowMs);

        Map<Integer, ZoneRoute> routes = new LinkedHashMap<>();
        Map<Integer, String> tagByZone = new LinkedHashMap<>();
        for (ZoneRow row : zoneRows) {
            tagByZone.put(row.zoneId(), row.tags());
        }
        List<LoginProperties.Zone> result = new ArrayList<>(zones.size());
        for (ZoneDefinition zone : zones) {
            int targetUnit = MergeRouteIndex.resolveUnit(zone.resourceId(), merges);
            ZoneRoute route = routeFor(zone.zoneId(), targetUnit, routing, nowMs);
            routes.put(Integer.valueOf(zone.zoneId()), route);
            String hostPort = displayHostPort(targetUnit, routing, tcpByNode);
            result.add(toZone(zone, hostPort, route.peer(), tagByZone.get(zone.zoneId())));
        }
        for (Map.Entry<Integer, Integer> entry : MergeRouteIndex.oldZoneTargets(merges).entrySet()) {
            int oldZoneId = entry.getKey().intValue();
            int targetUnit = entry.getValue().intValue();
            routes.put(Integer.valueOf(oldZoneId), routeFor(oldZoneId, targetUnit, routing, nowMs));
        }
        return new LoadedZones(result, routes, loadRegisterFullZoneIds(), routing.routeVersion(),
                routing.ttlMs());
    }

    /**
     * 展示地址按动态 owner 节点取 {@code nodeconfig.TcpHostPort}（不是静态 ZoneUnit.NodeId）。
     */
    private static String displayHostPort(int targetUnit, UnitRouteSnapshot routing,
                                          Map<Integer, String> tcpByNode) {
        UnitRoute unit = routing.units().get(Integer.valueOf(targetUnit));
        if (unit == null || unit.ownerNodeId() <= 0) {
            return "";
        }
        return tcpByNode.getOrDefault(Integer.valueOf(unit.ownerNodeId()), "");
    }

    private static ZoneRoute routeFor(int zoneId, int targetUnit, UnitRouteSnapshot routing, long nowMs) {
        UnitRoute unit = routing.units().get(Integer.valueOf(targetUnit));
        long version = unit == null ? routing.routeVersion() : unit.routeVersion();
        if (routing.expiredAt(nowMs)) {
            return ZoneRoute.unavailable(zoneId, targetUnit, version);
        }
        if (unit == null) {
            return ZoneRoute.unavailable(zoneId, targetUnit, routing.routeVersion());
        }
        if (unit.held()) {
            return ZoneRoute.held(zoneId, targetUnit, unit.peerHostPort(), unit.releaseGroup(),
                    unit.ownerEpoch(), unit.minClientAsset(), unit.minClientVersion(), unit.routeVersion());
        }
        if (!unit.available()) {
            return ZoneRoute.unavailable(zoneId, targetUnit, unit.routeVersion());
        }
        return ZoneRoute.available(zoneId, targetUnit, unit.peerHostPort(), unit.releaseGroup(),
                unit.ownerEpoch(), unit.minClientAsset(), unit.minClientVersion(), unit.routeVersion());
    }

    private List<MergeRouteIndex.Merge> loadMergeRows() {
        try {
            return jdbc.query(SQL_MERGES, ResourceZoneLoader::mapMerge);
        } catch (com.zyd.game.jdbc.DataAccessException e) {
            // 老库可能尚未建立可选的 zonemergerecord；其余 SQL 错误不能被吞成「没有合服」。
            if ("42S02".equals(e.sqlState())) {
                return List.of();
            }
            throw e;
        }
    }

    /**
     * 读满员区服快照。只读、失败降级为空集并 WARN（旧库/瞬时故障不得让目录不可用，
     * 也不得据此误报满员）。
     */
    private Set<Integer> loadRegisterFullZoneIds() {
        try {
            java.util.Set<Integer> full = new java.util.LinkedHashSet<>();
            for (RegisterRow row : jdbc.query(SQL_REGISTER_FULL, ResourceZoneLoader::mapRegister)) {
                if (row.enableLimitRegister && row.maxRegisterCount > 0
                        && row.registerCount >= row.maxRegisterCount) {
                    full.add(Integer.valueOf(row.zoneId));
                }
            }
            return Set.copyOf(full);
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(ResourceZoneLoader.class).warn(
                    "读取区服满员快照失败（可能尚未执行 07-resource.schema.sql），本次不标记满员：{}",
                    e.getClass().getSimpleName());
            return Set.of();
        }
    }

    private record ZoneRow(int zoneId, String name, int resourceId, long openTimeMs, boolean isUsing,
                           Long runStartMs, Long runEndMs, String tags) {
    }

    private record NodeRow(int nodeId, String tcpHostPort) {
    }

    private record RegisterRow(int zoneId, boolean enableLimitRegister, int maxRegisterCount,
                               long registerCount) {
    }
}