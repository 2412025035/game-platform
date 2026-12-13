package com.zyd.game.gm.mail;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.zyd.game.jdbc.SqlExecutor;

/** 只读资源库的区服/合服单元目录；解析不出成员时由调用方拒绝创建。 */
public final class JdbcGmMailZoneDirectory implements GmMailZoneDirectory {

    private final SqlExecutor resource;

    public JdbcGmMailZoneDirectory(SqlExecutor resource) {
        this.resource = resource;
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
