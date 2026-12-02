package com.zyd.game.rpc.warzone.store;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import javax.sql.DataSource;

import com.zyd.game.base.util.Digests;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.zone.ZoneDefinition;
import com.zyd.game.misc.zone.ZoneDirectoryException;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneResourceDefinition;
import com.zyd.game.misc.zone.ZoneStatus;

/**
 * 用 JDBC 实现的「区服目录」数据源（{@code Supplier<ZoneDirectorySnapshot>}）：
 * 从<b>资源库</b>的 {@code ZoneConfig} + {@code ZoneResource} 读出全部区服与合服单元。
 *
 * <p><b>定位</b>：内部实现，由发布角色组合根装配（{@code WarZonePublishRole} 的第四个注入）。
 * 它读的是<b>外部工程的结构</b>（见 {@code platform/db/schema/90-external-schema-mirror.sql} 的说明），
 * 只读、不建表、不写。
 *
 * <p><b>为什么目录版本是「内容哈希」而不是「时间戳」或「自增」</b>：
 * {@code WarZoneDigest} 把 {@code directoryVersion} 算进摘要，而摘要决定「同一期重发是不是幂等命中」。
 * 若版本随时间变化（例如取 {@code now}），那么每一轮 tick 都会得到新摘要 →
 * 周期发布每次都会当成「新内容」写一条记录，同一期会出现很多版本；
 * 若版本取自增序列，重启归零又会把两份不同内容说成同一版本。
 * 取内容哈希的语义正好是我们要的：<b>目录内容不变 → 版本不变 → 摘要不变 → 幂等命中</b>；
 * 目录内容变了（开新服 / 合服 / 改开服时间）→ 版本变。
 * 代价写在明处：{@code DirectoryVersion} 不再单调递增，所以它只能用来「判等」，不能用来「判新旧」。
 *
 * <p><b>状态映射只有三态，且不臆造 {@code MAINTENANCE}</b>：资源库里没有「维护中」这一列，
 * 能读到的只有 {@code IsUsing} 与运行起止时间。所以：
 * <ul>
 *   <li>{@code IsUsing = 0} → {@link ZoneStatus#CLOSED}（停用）；</li>
 *   <li>{@code RunStartDateTime} 在未来 → {@link ZoneStatus#CLOSED}（登记了但还没开服）；</li>
 *   <li>{@code RunEndDateTime} 已过 → {@link ZoneStatus#CLOSED}（已关服）；</li>
 *   <li>其余 → {@link ZoneStatus#OPEN}。</li>
 * </ul>
 * {@code MAINTENANCE} 需要运营单独标记，本类<b>不会</b>猜出来 —— 猜出来的后果是「维护中的服被悄悄排进战区」，
 * 而战区一旦发布就影响结算。要支持它就得在资源库里加一列，不是在这里加分支。
 *
 * <p><b>空目录直接失败</b>：{@code ZoneConfig} 一行都没有时抛 {@link ZoneDirectoryException}，
 * 不返回空快照 —— 空快照发布出去就是「所有服都不在任何战区」，
 * 从外部看只是「战区没了」，查不出是连错了库还是表被清了。
 *
 * <p><b>读不用事务</b>：两条独立查询，各自是一次已提交读。中途换目录（运营改了服）只会让
 * 这一次快照「区服是旧的、资源是新的」，而 {@code ZoneDirectorySnapshot} 的构造校验
 * （资源引用了不存在的 zoneId、一个 zoneId 属于两个合服单元）会把它挡成异常 ——
 * 也就是说这种不一致不会静默通过，下一次 tick 会重新读。
 *
 * <p><b>并发</b>：本类无状态（只持有 {@link Jdbc} 与时钟），可多线程共享；每次 {@link #get()}
 * 都真读库（发布角色每轮 tick 调一次，间隔 60 秒，不是热路径）。
 */
public final class JdbcZoneDirectorySource implements Supplier<ZoneDirectorySnapshot> {

    private static final String SQL_ZONES =
            "SELECT ZoneId, Name, ZoneResourceId, OpenDateTime, IsUsing, "
                    + "NULLIF(RunStartDateTime, '0000-00-00 00:00:00') AS RunStartDateTime, "
                    + "NULLIF(RunEndDateTime, '0000-00-00 00:00:00') AS RunEndDateTime "
                    + "FROM ZoneConfig ORDER BY ZoneId";

    private static final String SQL_RESOURCES =
            "SELECT ZoneResourceId, ZoneDbName FROM ZoneResource ORDER BY ZoneResourceId";

    private final Jdbc jdbc;

    private final LongSupplier clock;

    public JdbcZoneDirectorySource(DataSource resourceDataSource, LongSupplier clock) {
        Objects.requireNonNull(resourceDataSource, "resourceDataSource");
        this.jdbc = new Jdbc(resourceDataSource);
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public ZoneDirectorySnapshot get() {
        long nowMs = clock.getAsLong();
        List<ZoneRow> zoneRows = jdbc.query(SQL_ZONES, JdbcZoneDirectorySource::mapZone);
        if (zoneRows.isEmpty()) {
            throw new ZoneDirectoryException("资源库 ZoneConfig 里一个区服都没有："
                    + "目录为空时发布出去等于「所有服都不在任何战区」，先确认连的是哪个库、表是否被清过");
        }
        List<ResourceRow> resourceRows = jdbc.query(SQL_RESOURCES, JdbcZoneDirectorySource::mapResource);

        Map<Integer, String> dbNameByResourceId = new LinkedHashMap<>();
        for (ResourceRow row : resourceRows) {
            dbNameByResourceId.put(row.resourceId(), blankToNull(row.zoneDbName()));
        }

        List<ZoneDefinition> zones = new ArrayList<>(zoneRows.size());
        for (ZoneRow row : zoneRows) {
            zones.add(new ZoneDefinition(row.zoneId(), row.name(), row.openTimeMs(),
                    statusOf(row.isUsing(), row.runStartMs(), row.runEndMs(), nowMs),
                    row.resourceId(), dbNameByResourceId.get(row.resourceId())));
        }

        Map<Integer, List<Integer>> zoneIdsByResourceId = new LinkedHashMap<>();
        for (ZoneDefinition zone : zones) {
            zoneIdsByResourceId.computeIfAbsent(zone.resourceId(), key -> new ArrayList<>()).add(zone.zoneId());
        }
        List<ZoneResourceDefinition> resources = new ArrayList<>(zoneIdsByResourceId.size());
        for (Map.Entry<Integer, List<Integer>> entry : zoneIdsByResourceId.entrySet()) {
            resources.add(new ZoneResourceDefinition(entry.getKey(), entry.getValue()));
        }

        return new ZoneDirectorySnapshot(contentVersion(zones, resources), nowMs, zones, resources);
    }

    /**
     * 目录版本 = 内容哈希（见类注释里为什么不是时间戳/自增）。
     * <p>只把「会影响划分结果」的字段算进去：{@code zoneId} / {@code resourceId} / 开服时间 / 状态 /
     * 隔离域。区服名字<b>不</b>参与 —— 改名不该让战区重新发布。
     */
    private static long contentVersion(List<ZoneDefinition> zones, List<ZoneResourceDefinition> resources) {
        StringBuilder text = new StringBuilder(256);
        for (ZoneDefinition zone : zones) {
            text.append(zone.zoneId()).append('|').append(zone.resourceId()).append('|')
                    .append(zone.openTimeMs()).append('|').append(zone.status().name()).append('\n');
        }
        for (ZoneResourceDefinition resource : resources) {
            text.append('r').append(resource.resourceId()).append('|')
                    .append(resource.zoneIds()).append('\n');
        }
        String hex = Digests.md5UnpaddedHex(text.toString());
        long value = Long.parseUnsignedLong(hex.substring(0, 16), 16) & Long.MAX_VALUE;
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

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static ZoneRow mapZone(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ZoneRow(
                rs.getInt("ZoneId"),
                rs.getString("Name"),
                rs.getInt("ZoneResourceId"),
                millisOrZero(rs.getTimestamp("OpenDateTime")),
                rs.getInt("IsUsing") > 0,
                millisOrNull(rs.getTimestamp("RunStartDateTime")),
                millisOrNull(rs.getTimestamp("RunEndDateTime")));
    }

    private static ResourceRow mapResource(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ResourceRow(rs.getInt("ZoneResourceId"), rs.getString("ZoneDbName"));
    }

    private static long millisOrZero(Timestamp timestamp) {
        return timestamp == null ? 0L : timestamp.getTime();
    }

    private static Long millisOrNull(Timestamp timestamp) {
        return timestamp == null ? null : Long.valueOf(timestamp.getTime());
    }

    private record ZoneRow(int zoneId, String name, int resourceId, long openTimeMs, boolean isUsing,
                           Long runStartMs, Long runEndMs) {
    }

    private record ResourceRow(int resourceId, String zoneDbName) {
    }
}
