package com.zyd.game.loginserver.zone;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.loginserver.LoginProperties;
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
 * 从<b>资源库</b>读一次区服目录：{@code zoneconfig} + {@code zoneunit} + {@code nodeconfig}。
 *
 * <p><b>为什么先构造 {@link ZoneDirectorySnapshot}</b>：它已经在构造期校验了
 * 「zoneId 唯一」「合服单元不引用不存在的服」「一个服只属于一个单元」这三条不变量。
 * 网关自己再写一遍解析，就等于维护第二套规则（见 {@code misc.zone} 的 package-info）。
 *
 * <p><b>地址从哪来</b>：{@code zoneunit.NodeId → nodeconfig.TcpHostPort}。目录里没有地址时
 * 该服<b>不标记为可登录</b>：「选服成功但地址未知」会让玩家拿到一个连不上的 hostPort。
 *
 * <p><b>开放判定</b>：{@link ZoneStatus#OPEN} 且地址存在。<b>不臆造</b>维护态：
 * 资源库没有「维护中」这一列（与 {@code server-rpc} 的 {@code JdbcZoneDirectorySource} 同一理由）。
 *
 * <p><b>空目录直接失败</b>：一行都没有说明连错库或表被清空，不能当成「没有服可登录」。
 *
 * <p><b>并发</b>：无状态（只持有 {@link Jdbc} 与时间基准），可多线程共享。
 *
 * <p><b>为什么不是 final</b>：目录缓存的用例要能注入「计数 / 会失败的加载器」，
 * 断言的是缓存语义（查了几次库、失败时保留旧值），不是 SQL 本身。
 */
public class ResourceZoneLoader {

    private static final String SQL_ZONES =
            "SELECT ZoneId, Name, ZoneUnitId, OpenDateTime, IsUsing, Tags, "
                    + "NULLIF(RunStartDateTime, '0000-00-00 00:00:00') AS RunStartDateTime, "
                    + "NULLIF(RunEndDateTime, '0000-00-00 00:00:00') AS RunEndDateTime "
                    + "FROM zoneconfig ORDER BY ZoneId";

    private static final String SQL_RESOURCES =
            "SELECT ZoneUnitId, NodeId FROM zoneunit ORDER BY ZoneUnitId";

    private static final String SQL_NODES =
            "SELECT NodeId, TcpHostPort, PeerHostPort FROM nodeconfig ORDER BY NodeId";

    private static final String SQL_MERGES =
            "SELECT FromZoneRIds, ToZoneRId, FromZoneIds FROM zonemergerecord ORDER BY RecordDateTime ASC";

    /**
     * 满员快照：按合服单元累计计数与区服上限配置比较。
     * 与 05/07 schema 的列名一致；旧库未跑 07 迁移（无 zone_register_counter）时由
     * {@link #loadRegisterFullZoneIds()} 捕获并返回空集，不阻断目录加载。
     */
    private static final String SQL_REGISTER_FULL =
            "SELECT z.ZoneId, z.EnableLimitRegister, z.MaxRegisterCount, COALESCE(c.RegisterCount, 0) "
                    + "FROM zoneconfig z LEFT JOIN zone_register_counter c ON c.ZoneUnitId = z.ZoneUnitId";

    private final Jdbc jdbc;

    /**
     * @param dataSource 资源库连接
     */
    public ResourceZoneLoader(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        this.jdbc = new Jdbc(dataSource);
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

    private static ResourceRow mapResource(ResultSet rs) throws SQLException {
        return new ResourceRow(rs.getInt("ZoneUnitId"), rs.getInt("NodeId"));
    }

    private static NodeRow mapNode(ResultSet rs) throws SQLException {
        return new NodeRow(rs.getInt("NodeId"), rs.getString("TcpHostPort"), rs.getString("PeerHostPort"));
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
     * 读一次资源库，校验目录不变量并转成网关的区服定义。
     *
     * @param nowMs 判定开服/关服的时间基准（由调用方传入，便于用例固定时钟）
     * @return 按 zoneId 升序的区服；不可变
     * @throws ZoneDirectoryException 目录为空或违反不变量
     */
    public List<LoginProperties.Zone> load(long nowMs) {
        return loadSnapshot(nowMs).zones();
    }

    /**
     * 同时读取节点互调地址与合服记录；路由和展示列表共用同一次目录内容。
     */
    public LoadedZones loadSnapshot(long nowMs) {
        List<ZoneRow> zoneRows = jdbc.query(SQL_ZONES, ResourceZoneLoader::mapZone);
        if (zoneRows.isEmpty()) {
            throw new ZoneDirectoryException("资源库 zoneconfig 里一个区服都没有："
                    + "先确认连的是哪个库、表是否被清过");
        }
        Map<Integer, Integer> nodeByResource = new LinkedHashMap<>();
        for (ResourceRow row : jdbc.query(SQL_RESOURCES, ResourceZoneLoader::mapResource)) {
            nodeByResource.put(row.resourceId(), row.nodeId());
        }
        Map<Integer, NodeRow> nodeById = new LinkedHashMap<>();
        for (NodeRow row : jdbc.query(SQL_NODES, ResourceZoneLoader::mapNode)) {
            nodeById.put(row.nodeId(), row);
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

        Map<Integer, String> peerByUnit = new LinkedHashMap<>();
        for (Map.Entry<Integer, Integer> entry : nodeByResource.entrySet()) {
            NodeRow node = nodeById.get(entry.getValue());
            peerByUnit.put(entry.getKey(), node == null ? "" : trimToEmpty(node.peerHostPort()));
        }

        List<LoginProperties.Zone> result = new ArrayList<>(zones.size());
        Map<Integer, ZoneRoute> routes = new LinkedHashMap<>();
        Map<Integer, String> tagByZone = new LinkedHashMap<>();
        for (ZoneRow row : zoneRows) {
            tagByZone.put(row.zoneId(), row.tags());
        }
        for (ZoneDefinition zone : zones) {
            NodeRow node = nodeById.get(nodeByResource.get(zone.resourceId()));
            String hostPort = node == null ? "" : node.tcpHostPort();
            String peer = peerByUnit.getOrDefault(zone.resourceId(), "");
            result.add(toZone(zone, hostPort, peer, tagByZone.get(zone.zoneId())));
            routes.put(zone.zoneId(), new ZoneRoute(zone.zoneId(), zone.resourceId(), peer));
        }
        routes.putAll(MergeRouteIndex.build(merges, peerByUnit));
        return new LoadedZones(result, routes, loadRegisterFullZoneIds());
    }

    private List<MergeRouteIndex.Merge> loadMergeRows() {
        try {
            return jdbc.query(SQL_MERGES, ResourceZoneLoader::mapMerge);
        } catch (com.zyd.game.jdbc.DataAccessException e) {
            // 老库可能尚未建立可选的 zonemergerecord；其余 SQL 错误不能被吞成“没有合服”。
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

    private record ResourceRow(int resourceId, int nodeId) {
    }

    private record NodeRow(int nodeId, String tcpHostPort, String peerHostPort) {
    }

    private record RegisterRow(int zoneId, boolean enableLimitRegister, int maxRegisterCount,
                               long registerCount) {
    }

}
