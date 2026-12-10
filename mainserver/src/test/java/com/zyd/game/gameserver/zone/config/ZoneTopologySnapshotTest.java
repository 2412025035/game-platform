package com.zyd.game.gameserver.zone.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import org.junit.Test;

/**
 * {@link ZoneTopologySnapshot} 的装配与查询（纯逻辑，不连库）。
 *
 * <h2>为什么值得单独测</h2>
 * 快照是热更的"原子切换点"：读方拿到的要么是上一轮、要么是这一轮。三条契约错了都不会报错：
 * <ul>
 *   <li><b>区服必须挂好合服单元</b> —— 没挂的话这里抛，而不是让后面某个 {@code getResourceConfig()}
 *       在别处 NPE（那时堆栈指不到"哪个服没挂"）；</li>
 *   <li><b>重定向索引与开服时间都在快照里</b> —— 登录路径读它们，不能出现"区服换了、索引还是旧的"；</li>
 *   <li><b>全部只读</b> —— 快照被多线程共享，任何可写视图都会让"读到一半被改"变成偶发数据错误。</li>
 * </ul>
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link ZoneTopologySnapshot#of} 里"单元为 null 就抛"的分支改成跳过该区服 →
 * {@link #zoneWithoutUnitFailsLoudly()} 红。
 */
public class ZoneTopologySnapshotTest {

    private static final long T0 = 1_700_000_000_000L;

    private static ZoneConfig zone(int zoneId, String name, int resourceId, long openMs) {
        return zone(zoneId, name, resourceId, openMs, null);
    }

    private static ZoneConfig zone(int zoneId, String name, int resourceId, long openMs, String userDbAlias) {
        return new ZoneConfig(zoneId, name, 0, resourceId, new Date(openMs), true, false,
                0, 1000, 5000, new Date(0L), new Date(4_000_000_000_000L),
                new Date(0L), new Date(4_000_000_000_000L),
                "", "", new Date(T0),
                Collections.<String>emptySet(), 0, userDbAlias);
    }

    private static ZoneResourceConfig unit(int id, ZoneConfig... zones) {
        ZoneResourceConfig config = new ZoneResourceConfig(id, "zone_db_" + id, "cache_redis1", null);
        for (ZoneConfig zone : zones) {
            config.addZoneConfig(zone);
        }
        return config;
    }

    @Test
    public void zonesAreQueryableByIdAndName() {
        ZoneConfig zone7 = zone(7, "s7", 70, T0);
        unit(70, zone7);

        ZoneTopologySnapshot snapshot = ZoneTopologySnapshot.of(
                Collections.singletonList(zone7), null, null);

        assertSame(zone7, snapshot.zoneById(7));
        assertSame("按名字也查得到", zone7, snapshot.zoneByName("s7"));
        assertNull(snapshot.zoneById(404));
        assertNull(snapshot.zoneByName("nope"));
        assertEquals(1, snapshot.zoneCount());
        assertEquals(1, snapshot.unitCount());
        assertNotNull(snapshot.unitById(70));
        assertEquals(Collections.singleton("s7"), snapshot.zoneNames());
    }

    @Test
    public void unitsAreDeduplicatedByResourceId() {
        ZoneConfig zone7 = zone(7, "s7", 70, T0);
        ZoneConfig zone8 = zone(8, "s8", 70, T0);
        unit(70, zone7, zone8);

        ZoneTopologySnapshot snapshot = ZoneTopologySnapshot.of(Arrays.asList(zone7, zone8), null, null);

        assertEquals("同一个单元只出现一次", 1, snapshot.unitCount());
        assertEquals(2, snapshot.zoneCount());
        assertEquals(Arrays.asList(7, 8), Arrays.asList(zone7.getZoneId(), zone8.getZoneId()));
    }

    @Test
    public void mergeRecordsBecomeTheRedirectIndex() {
        ZoneConfig zone7 = zone(7, "s7", 70, T0);
        unit(70, zone7);
        ZoneMergeRecord record = new ZoneMergeRecord("t1", new Date(T0), Arrays.asList(60), 70,
                Arrays.asList(7), Arrays.asList(1, 2), true);

        ZoneTopologySnapshot snapshot = ZoneTopologySnapshot.of(
                Collections.singletonList(zone7), Collections.singletonList(record), null);

        assertEquals("老区号 1 属于单元 60 → 并进了单元 70",
                java.util.OptionalInt.of(70), snapshot.redirectIndex().targetResourceIdOf(1));
        assertEquals("老区号 2 同理",
                java.util.OptionalInt.of(70), snapshot.redirectIndex().targetResourceIdOf(2));
        assertTrue("没被合掉的区号不重定向",
                snapshot.redirectIndex().targetResourceIdOf(99).isEmpty());
    }

    @Test
    public void openTimesAreKeptForMergedAwayZones() {
        ZoneConfig zone7 = zone(7, "s7", 70, T0);
        unit(70, zone7);

        ZoneTopologySnapshot snapshot = ZoneTopologySnapshot.of(
                Collections.singletonList(zone7), null,
                java.util.Map.of(7, new Date(T0), 1, new Date(T0 - 86_400_000L)));

        assertEquals(new Date(T0), snapshot.openTimeOf(7));
        assertNotNull("已被合掉的老区也要能查到开服时间", snapshot.openTimeOf(1));
        assertNull("不存在的区服返回 null", snapshot.openTimeOf(404));
        assertEquals("开服当天算第 1 天", 1, snapshot.openDaysOf(7, T0));
        assertEquals("老区按自己的开服时间算天数（比目标区早一天 → 第 2 天）",
                2, snapshot.openDaysOf(1, T0));
        assertEquals("查不到开服时间 → 0 天", 0, snapshot.openDaysOf(404, T0));
    }

    /**
     * 快照必须同时给出「玩家落哪个库」的唯一真源，并且<b>已合服老区仍能命中自己的库</b>。
     *
     * <p>合服后玩家表 0 迁移：1、2 服玩家永远落 {@code user_z1}/{@code user_z2}，
     * 而它们已经 {@code IsUsing=0}、不再作为区服加载，只存在于合服记录的 {@code fromZoneIdList} 里。
     * 漏掉它们 = 老区玩家登录查不到库。
     */
    @Test
    public void userDbRouteTableCoversMergedAwayZonesAndMatchesUnitScan() {
        ZoneConfig zone7 = zone(7, "s7", 70, T0);
        unit(70, zone7);
        ZoneMergeRecord record = new ZoneMergeRecord("t1", new Date(T0), Arrays.asList(60), 70,
                Arrays.asList(7), Arrays.asList(1, 2), true);

        ZoneTopologySnapshot snapshot = ZoneTopologySnapshot.of(
                Collections.singletonList(zone7), Collections.singletonList(record), null);
        UserDbRouteTable table = snapshot.userDbRouteTable();

        assertEquals("活着的区服", "user_z7", table.userDbAliasOfZone(7).orElse(null));
        assertEquals("已合掉的老区仍映射到自己的库（0 迁移）", "user_z1",
                table.userDbAliasOfZone(1).orElse(null));
        assertEquals("老区玩家按 userId 也能反解", "user_z2",
                table.userDbAliasOfUser(ZoneUserIdCodec.encode(2, 9)).orElse(null));
        assertEquals("单元全库列表 = 活着的区 + 已并入的老区，且与单人路由同源",
                Arrays.asList("user_z1", "user_z2", "user_z7"), table.userDbAliasesOfUnit(70));
    }

    @Test
    public void explicitUserDbAliasOverridesTheDefaultName() {
        ZoneConfig zone7 = zone(7, "s7", 70, T0, "user_shared");
        unit(70, zone7);

        ZoneTopologySnapshot snapshot = ZoneTopologySnapshot.of(Collections.singletonList(zone7), null, null);
        UserDbRouteTable table = snapshot.userDbRouteTable();

        assertEquals("显式别名覆盖默认命名 user_z7", "user_shared",
                table.userDbAliasOfZone(7).orElse(null));
        assertEquals("单元全库列表用的是同一个别名",
                Collections.singletonList("user_shared"), table.userDbAliasesOfUnit(70));
    }

    @Test
    public void unitIdOfUserResolvesAliveAndMergedAwayZones() {
        ZoneConfig zone7 = zone(7, "s7", 70, T0);
        unit(70, zone7);
        ZoneMergeRecord record = new ZoneMergeRecord("t1", new Date(T0), Arrays.asList(60), 70,
                Arrays.asList(7), Arrays.asList(1, 2), true);

        ZoneTopologySnapshot snapshot = ZoneTopologySnapshot.of(
                Collections.singletonList(zone7), Collections.singletonList(record), null);

        assertEquals("活着的 7 服玩家 → 单元 70",
                java.util.OptionalInt.of(70), snapshot.unitIdOfUser(ZoneUserIdCodec.encode(7, 1)));
        assertEquals("已并入的老区 1 服玩家 → 目标单元 70（走合服重定向）",
                java.util.OptionalInt.of(70), snapshot.unitIdOfUser(ZoneUserIdCodec.encode(1, 42)));
        assertTrue("非法 id 不抛、返回空",
                snapshot.unitIdOfUser(1L).isEmpty());
        assertTrue("既不是活区也没有重定向 → 空",
                snapshot.unitIdOfUser(ZoneUserIdCodec.encode(9, 1)).isEmpty());
    }

    @Test
    public void unitIdOfUserDoesNotReturnUnitsHostedByAnotherProcess() {
        ZoneConfig zone7 = zone(7, "s7", 70, T0);
        unit(70, zone7);
        // 老区 1 并入单元 80，但本快照里没有单元 80（别的进程承载）
        ZoneMergeRecord record = new ZoneMergeRecord("t1", new Date(T0), Arrays.asList(60), 80,
                Arrays.asList(9), Arrays.asList(1), true);

        ZoneTopologySnapshot snapshot = ZoneTopologySnapshot.of(
                Collections.singletonList(zone7), Collections.singletonList(record), null);

        assertTrue("目标单元不在本机快照里 → 空（不把别的进程的单元当成自己的）",
                snapshot.unitIdOfUser(ZoneUserIdCodec.encode(1, 1)).isEmpty());
    }

    @Test
    public void unitIdOfUserAnywhereResolvesUnitsHostedByOtherProcesses() {
        ZoneConfig zone7 = zone(7, "s7", 70, T0);
        unit(70, zone7);
        // 全局视图：9 服属于单元 80（本机不承载），单元 80 归节点 2
        ZoneTopologySnapshot snapshot = ZoneTopologySnapshot.of(
                Collections.singletonList(zone7), null, null, NodeDirectory.empty(),
                java.util.Map.of(7, 70, 9, 80),
                java.util.Map.of(70, 1, 80, 2));

        assertEquals("本机口径：9 服不在本机，查不到",
                java.util.OptionalInt.empty(), snapshot.unitIdOfUser(ZoneUserIdCodec.encode(9, 1)));
        assertEquals("全局口径：9 服 → 单元 80（跨进程投递用）",
                java.util.OptionalInt.of(80), snapshot.unitIdOfUserAnywhere(ZoneUserIdCodec.encode(9, 1)));
        assertEquals("单元 80 归节点 2", java.util.OptionalInt.of(2), snapshot.nodeIdOfUnit(80));
        assertEquals("本机单元同样可查", java.util.OptionalInt.of(70),
                snapshot.unitIdOfUserAnywhere(ZoneUserIdCodec.encode(7, 1)));
        assertTrue("未登记的单元查不到节点", snapshot.nodeIdOfUnit(404).isEmpty());
    }

    @Test
    public void zoneWithoutUnitFailsLoudly() {
        ZoneConfig orphan = zone(7, "s7", 70, T0);
        // 故意不调 unit(...)：orphan 的 resourceConfig 仍是 null
        try {
            ZoneTopologySnapshot.of(Collections.singletonList(orphan), null, null);
            fail("区服没有挂合服单元必须抛 —— 静默跳过会让「少一个服」变成没人知道的空档");
        } catch (IllegalStateException expected) {
            assertTrue("消息里要带 zoneId：" + expected.getMessage(),
                    expected.getMessage().contains("zoneId=7"));
        }
    }

    @Test
    public void emptySnapshotAnswersNothing() {
        ZoneTopologySnapshot snapshot = ZoneTopologySnapshot.empty();

        assertEquals(0, snapshot.zoneCount());
        assertEquals(0, snapshot.unitCount());
        assertNull(snapshot.zoneById(7));
        assertNull(snapshot.unitById(70));
        assertTrue(snapshot.redirectIndex().targetResourceIdOf(1).isEmpty());
        assertNull(snapshot.openTimeOf(7));
        assertSame("empty() 每次返回同一份", ZoneTopologySnapshot.empty(), snapshot);
    }
}
