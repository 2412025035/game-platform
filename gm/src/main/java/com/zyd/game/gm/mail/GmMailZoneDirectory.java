package com.zyd.game.gm.mail;

import java.util.List;

/** 广播范围解析：ZONE 返回自身；UNIT 返回创建时冻结的全部原始区。 */
public interface GmMailZoneDirectory extends AutoCloseable {

    @Override
    default void close() {
    }

    List<Integer> zonesOfUnit(int unitId);

    List<ZoneOption> listZones();

    List<UnitOption> listUnits();

    record ZoneOption(int zoneId, String name, int unitId) {
    }

    record UnitOption(int unitId, List<Integer> originZoneIds) {
    }
}
