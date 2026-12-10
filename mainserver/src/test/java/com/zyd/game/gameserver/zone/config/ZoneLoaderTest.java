package com.zyd.game.gameserver.zone.config;

import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.jdbc.Jdbc;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * {@link ZoneLoader} 在<b>真实数据库</b>上的加载契约。
 *
 * <h2>为什么必须带库测</h2>
 * 它做的全是"SQL + 组装"：列名、{@code REPLACE ZoneState} 的主键、{@code ZoneMergeRecord} 的过滤、
 * 单元缺失时跳过。用假实现测只能证明分支走过，证明不了"库里的列真的能对上"。
 *
 * <h2>它钉住的四条</h2>
 * <ol>
 *   <li><b>双向链接</b>：{@code loadZoneConfigList()} 之后，区服配置能拿到单元配置、
 *       单元配置的 {@code zoneIdList} 里有该区服；</li>
 *   <li><b>单元缺失只跳过不抛</b>：区服引用一个不存在的单元时，该服不进结果、其余照常；</li>
 *   <li><b>{@code ignoreNotUsing}</b>：{@code IsUsing=0} 的服可被跳过；</li>
 *   <li><b>心跳 REPLACE 的幂等</b>：同一 {@code (ZoneId, ImageId)} 写两次是覆盖而不是插两行
 *       （主键写错会让在线人数翻倍，而这在监控上看像"人数虚高"）。</li>
 * </ol>
 *
 * <h2>为什么是 {@code SimpleDb} 而不是 {@code DbManager}</h2>
 * {@link ZoneLoader} 收的是外部的 {@link Db}，生产上它来自 {@code DbManager}（由 {@code DbConfigInitial} 装配），
 * 而用例里不启动那条链（它要读 {@code msWorkspaceConfig.xml}）。所以测试库由
 * {@link ZoneFixtureDatabase} 用 {@code SimpleDb} 打开 —— 与生产是同一个实现族，不改变被测行为。
 *
 * <h2>缺省跳过</h2>
 * 驱动不进 pom（MySQL Connector/J 是 GPL-2.0），用 {@code -Dplatform.db.properties=<仓库外文件>} 开启。
 * 打开测试库的全部细节（含三条跳过条件）都在 {@link ZoneFixtureDatabase} 一处。
 */
public class ZoneLoaderTest {

    private static Jdbc jdbc;

    private static Db fixtureDb;

    @BeforeClass
    public static void openDatabase() {
        ZoneFixtureDatabase.open();
        jdbc = ZoneFixtureDatabase.jdbc();
        fixtureDb = ZoneFixtureDatabase.db();
    }

    @Before
    public void cleanTables() {
        ZoneFixtureDatabase.clean();
    }

    private static void insertResource(int id, String zoneDbName, String redis) {
        ZoneFixtureDatabase.insertResource(id, zoneDbName, redis);
    }

    private static void insertZone(int zoneId, String name, int zoneResourceId, boolean using) {
        ZoneFixtureDatabase.insertZone(zoneId, name, zoneResourceId, using);
    }

    @Test
    public void loadsZonesAndLinksThemToTheirResource() {
        insertResource(70, "zone_db_70", "cache_redis1");
        insertZone(7, "s7", 70, true);
        insertZone(8, "s8", 70, true);

        ZoneLoader loader = new ZoneLoader(fixtureDb, fixtureDb);
        List<ZoneConfig> zones = loader.loadZoneConfigList();

        assertEquals(2, zones.size());
        ZoneConfig zone7 = findZone(zones, 7);
        assertNotNull(zone7);
        assertNotNull("区服配置必须能拿到单元配置", zone7.getResourceConfig());
        assertEquals(70, zone7.getResourceConfig().getZoneResourceId());
        assertEquals("单元配置的区服列表要包含这两个服",
                Arrays.asList(7, 8), zone7.getResourceConfig().getZoneIdList());
        assertEquals("单元配置也要能从区服反查到（同一份对象）",
                zone7.getResourceConfig(), findZone(zones, 8).getResourceConfig());
    }

    @Test
    public void zoneReferencingAMissingResourceIsSkippedNotThrown() {
        insertResource(70, "zone_db_70", "cache_redis1");
        insertZone(7, "s7", 70, true);
        insertZone(9, "s9-orphan", 99, true);

        List<ZoneConfig> zones = new ZoneLoader(fixtureDb, fixtureDb).loadZoneConfigList();

        assertEquals("引用不存在单元的服被跳过，其余照常加载", 1, zones.size());
        assertEquals(7, zones.get(0).getZoneId());
    }

    @Test
    public void ignoreNotUsingSkipsDisabledZones() {
        insertResource(70, "zone_db_70", "cache_redis1");
        insertZone(7, "s7", 70, true);
        insertZone(8, "s8-off", 70, false);

        ZoneLoader loader = new ZoneLoader(fixtureDb, fixtureDb);
        assertEquals("默认全加载", 2, loader.loadZoneConfigList().size());
        assertEquals("ignoreNotUsing 只留启用的", 1, loader.loadZoneConfigList(true).size());
    }

    @Test
    public void mergeRecordsAreAttachedToTheirTargetResource() {
        insertResource(60, "zone_db_60", "cache_redis1");
        insertResource(70, "zone_db_70", "cache_redis1");
        jdbc.update("INSERT INTO ZoneMergeRecord (TaskIdentifier, RecordDateTime, FromZoneRIds, ToZoneRId,"
                + " ToZoneIds, FromZoneIds, EnableActivity) VALUES (?,?,?,?,?,?,?)",
                "t1", "2026-01-01 00:00:00", "60", 70, "7", "1,2", 1);

        Map<Integer, ZoneResourceConfig> resources = new ZoneLoader(fixtureDb, fixtureDb)
                .loadZoneResourceConfigMap();

        assertEquals("目标单元拿到这条记录", 1, resources.get(70).getZoneMergeRecordList().size());
        assertTrue("来源单元拿不到（过滤按 toZoneRId）", resources.get(60).getZoneMergeRecordList().isEmpty());
        assertTrue("EnableActivity=1 要读成 true（tinyint 不能用 parseBoolean）",
                resources.get(70).getZoneMergeRecordList().get(0).enableActivity);
    }

    @Test
    public void heartbeatReplaceIsIdempotentPerZoneAndImage() {
        ZoneLoader loader = new ZoneLoader(fixtureDb, fixtureDb);
        loader.keepHeartbeat(Collections.singletonList(new ZoneLoader.ZoneImageInfo(7, 1, "10.0.0.1", 9000, 10, 5000)));
        loader.keepHeartbeat(Collections.singletonList(new ZoneLoader.ZoneImageInfo(7, 1, "10.0.0.1", 9000, 25, 5000)));
        loader.keepHeartbeat(Arrays.asList(
                new ZoneLoader.ZoneImageInfo(7, 2, "10.0.0.2", 9000, 5, 5000),
                new ZoneLoader.ZoneImageInfo(8, 1, "10.0.0.3", 9000, 3, 5000)));

        Map<String, Integer> counts = new LinkedHashMap<String, Integer>();
        jdbc.query("SELECT ZoneId, ImageId, CurUserCount FROM ZoneState ORDER BY ZoneId, ImageId",
                resultSet -> {
                    counts.put(resultSet.getInt("ZoneId") + "#" + resultSet.getInt("ImageId"),
                            resultSet.getInt("CurUserCount"));
                    // 必须返回非 null：Jdbc 的 query 用 List.copyOf 收结果，null 元素会直接 NPE。
                    return Integer.valueOf(resultSet.getInt("CurUserCount"));
                });

        assertEquals("(7,1) 只保留一行（REPLACE 而不是 INSERT）", 3, counts.size());
        assertEquals("第二次上报覆盖第一次", Integer.valueOf(25), counts.get("7#1"));
        assertEquals(Integer.valueOf(5), counts.get("7#2"));
        assertEquals(Integer.valueOf(3), counts.get("8#1"));
    }

    @Test
    public void emptyHeartbeatDoesNotTouchTheDatabase() {
        ZoneLoader loader = new ZoneLoader(fixtureDb, fixtureDb);
        loader.keepHeartbeat(Collections.<ZoneLoader.ZoneImageInfo>emptyList());
        loader.keepHeartbeat(null);
        assertEquals("空批次不发 SQL", 0, countZoneState());
    }

    @Test
    public void heartbeatPeriodIsFiveSecondsAndDeathIsThreeBeats() {
        assertEquals(5000, new ZoneLoader(fixtureDb, fixtureDb).getHeartbeatPeriodMS());
        assertEquals("单次丢包不该让区服消失", 15, ZoneLoader.DEATH_TIME_SECONDS);
    }

    @Test
    public void insertAndDeleteMergeRecordRoundTrips() {
        insertResource(70, "zone_db_70", "cache_redis1");
        ZoneLoader loader = new ZoneLoader(fixtureDb, fixtureDb);

        loader.insertZoneMergeRecord("t9", new Date(1_700_000_000_000L),
                Arrays.asList(60, 61), 70, Arrays.asList(7), Arrays.asList(1, 2));
        List<ZoneMergeRecord> records = loader.loadZoneMergeRecordList();
        assertEquals(1, records.size());
        assertEquals("t9", records.get(0).taskIdentifier);
        assertEquals(70, records.get(0).toZoneRId);
        assertEquals(Arrays.asList(60, 61), records.get(0).fromZoneRIdList);

        loader.deleteZoneMergeRecord("t9");
        assertTrue("删除后读不到", loader.loadZoneMergeRecordList().isEmpty());
    }

    @Test
    public void zoneIdToResourceIdMapIsLoaded() {
        insertResource(70, "zone_db_70", "cache_redis1");
        insertZone(7, "s7", 70, true);
        insertZone(8, "s8", 70, true);

        Map<Integer, Integer> map = new ZoneLoader(fixtureDb, fixtureDb).loadZoneId2ZoneResourceIdMap();
        assertEquals(2, map.size());
        assertEquals(Integer.valueOf(70), map.get(7));
        assertEquals(Integer.valueOf(70), map.get(8));
    }

    @Test
    public void globalMapsCoverAllZonesAndUnitNodes() {
        insertResource(70, "zone_db_70", "cache_redis1");
        insertZone(7, "s7", 70, true);
        insertZone(8, "s8-off", 70, false);

        ZoneLoader loader = new ZoneLoader(fixtureDb, fixtureDb);
        Map<Integer, Integer> zoneToUnit = loader.loadZoneIdToUnitIdMap();
        assertEquals("启用的区", Integer.valueOf(70), zoneToUnit.get(7));
        assertNull("停用（IsUsing=0）且没被合服的区不该能被路由：它不在映射里", zoneToUnit.get(8));

        Map<Integer, Integer> unitToNode = loader.loadUnitIdToNodeIdMap();
        assertTrue("单元 → 节点必须能查到（值为 0 表示没回填，但键要在）",
                unitToNode.containsKey(Integer.valueOf(70)));
    }

    private static int countZoneState() {
        return jdbc.query("SELECT COUNT(*) AS c FROM ZoneState", resultSet -> resultSet.getInt("c")).get(0);
    }

    private static ZoneConfig findZone(List<ZoneConfig> zones, int zoneId) {
        for (ZoneConfig zone : zones) {
            if (zone.getZoneId() == zoneId) {
                return zone;
            }
        }
        return null;
    }
}
