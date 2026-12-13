package com.zyd.game.gm.mail;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.zaxxer.hikari.HikariDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.SqlExecutor;
import com.zyd.game.jdbc.pool.HikariPools;

/** 只读资源库的区服/合服单元目录；解析不出成员时由调用方拒绝创建。 */
public final class JdbcGmMailZoneDirectory implements GmMailZoneDirectory {

    private final SqlExecutor resource;
    private final HikariDataSource dataSource;

    public JdbcGmMailZoneDirectory(SqlExecutor resource) {
        this(resource, null);
    }

    private JdbcGmMailZoneDirectory(SqlExecutor resource, HikariDataSource dataSource) {
        this.resource = resource;
        this.dataSource = dataSource;
    }

    /** 未配置资源库时返回空目录；只有真正查询 ZONE/UNIT 才报配置缺失。 */
    public static GmMailZoneDirectory connected(String url, String user, String password,
                                                 String driver) {
        HikariDataSource pool = HikariPools.create(url, user, password, driver,
                null, "gm-mail-zone");
        return new JdbcGmMailZoneDirectory(new Jdbc(pool), pool);
    }

    public static GmMailZoneDirectory unavailable(String reason) {
        return new GmMailZoneDirectory() {
            @Override
            public List<Integer> zonesOfUnit(int unitId) {
                throw new IllegalStateException("区服目录未配置：" + reason);
            }

            @Override
            public List<ZoneOption> listZones() {
                return List.of();
            }

            @Override
            public List<UnitOption> listUnits() {
                return List.of();
            }
        };
    }

    @Override
    public void close() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Override
    public List<Integer> zonesOfUnit(int unitId) {
        if (unitId <= 0) {
            throw new IllegalArgumentException("unitId 必须为正");
        }
        Set<Integer> zones = new LinkedHashSet<>();
        zones.addAll(resource.query("SELECT ZoneId FROM zoneconfig WHERE ZoneUnitId=? ORDER BY ZoneId",
                rs -> rs.getInt(1), unitId));
        List<String> merged = resource.query(
                "SELECT FromZoneIds FROM zonemergerecord WHERE ToZoneRId=?",
                rs -> rs.getString(1), unitId);
        for (String text : merged) {
            zones.addAll(parseIds(text));
        }
        if (zones.isEmpty()) {
            throw new IllegalArgumentException("合服单元 " + unitId + " 没有任何原始区，拒绝创建广播");
        }
        return List.copyOf(zones);
    }

    @Override
    public List<ZoneOption> listZones() {
        return resource.query("SELECT ZoneId, Name, ZoneUnitId FROM zoneconfig ORDER BY ZoneId",
                rs -> new ZoneOption(rs.getInt(1), rs.getString(2), rs.getInt(3)));
    }

    @Override
    public List<UnitOption> listUnits() {
        List<Integer> ids = resource.query("SELECT ZoneUnitId FROM zoneunit ORDER BY ZoneUnitId",
                rs -> rs.getInt(1));
        List<UnitOption> result = new ArrayList<>(ids.size());
        for (Integer id : ids) {
            result.add(new UnitOption(id, zonesOfUnit(id)));
        }
        return List.copyOf(result);
    }

    private static List<Integer> parseIds(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<Integer> result = new ArrayList<>();
        for (String part : text.split(",")) {
            String value = part.trim();
            if (!value.isEmpty()) {
                result.add(Integer.parseInt(value));
            }
        }
        return result;
    }
}
