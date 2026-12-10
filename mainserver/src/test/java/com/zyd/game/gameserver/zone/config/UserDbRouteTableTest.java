package com.zyd.game.gameserver.zone.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

/**
 * {@link UserDbRouteTable} 的口径（纯逻辑）。
 *
 * <h2>为什么值得单独测</h2>
 * 这张表是「玩家落哪个库」的唯一真源，单人读写与全服扫库都靠它。两类错误都<b>不会抛异常</b>：
 * <ul>
 *   <li><b>已合服老区漏登记</b>：老区玩家登录时查不到库（或落到默认库），表现为「老区玩家数据丢失」；</li>
 *   <li><b>单元全库列表与单人路由不同源</b>：扫库扫到单人读写永远不用的库，发奖/统计对不上。</li>
 * </ul>
 *
 * <h2>敏感性（1:1）</h2>
 * 本类只验证「给了单元成员之后，列表怎么算」。真正把「已合服老区」喂进来的地方是
 * {@code ZoneTopologySnapshot#buildUserDbRouteTable}，那里的 1:1 敏感性验证在
 * {@code ZoneTopologySnapshotTest#userDbRouteTableCoversMergedAwayZonesAndMatchesUnitScan}
 * （去掉重定向那一步 → 单元列表只剩 {@code [user_z7]}）。
 */
public class UserDbRouteTableTest {

    @Test
    public void routesByOriginZoneId() {
        UserDbRouteTable table = table(Collections.<Integer, String>emptyMap(),
                zoneIds(7, 8),
                units(unit(70, 7, 8)));

        assertEquals("user_z7", table.userDbAliasOfZone(7).orElse(null));
        assertEquals("user_z8", table.userDbAliasOfZone(8).orElse(null));
        assertEquals("7 服第 123 号 → user_z7", "user_z7",
                table.userDbAliasOfUser(ZoneUserIdCodec.encode(7, 123)).orElse(null));
        assertEquals("8 服第 1 号 → user_z8", "user_z8",
                table.userDbAliasOfUser(ZoneUserIdCodec.encode(8, 1)).orElse(null));
    }

    @Test
    public void mergedAwayZoneDbRemainsInUnitDbList() {
        // 5 服已并入 70 单元（玩家表 0 迁移：5 服玩家永远落 user_z5）
        UserDbRouteTable table = table(Collections.<Integer, String>emptyMap(),
                zoneIds(5, 7),
                units(unit(70, 5, 7)));

        assertEquals("老区玩家仍命中原库（0 迁移）", "user_z5",
                table.userDbAliasOfUser(ZoneUserIdCodec.encode(5, 42)).orElse(null));
        assertEquals("单元全库列表必须包含已合入的老区库",
                Arrays.asList("user_z5", "user_z7"), table.userDbAliasesOfUnit(70));
    }

    @Test
    public void unitDbListIsExactlyTheSetOfSingleUserRoutes() {
        UserDbRouteTable table = table(Collections.<Integer, String>emptyMap(),
                zoneIds(3, 4, 5),
                units(unit(70, 3, 5), unit(71, 4)));

        Set<String> fromUnit70 = new LinkedHashSet<String>(table.userDbAliasesOfUnit(70));
        Set<String> fromSingleRoutes = new LinkedHashSet<String>();
        for (int zoneId : new int[]{3, 5}) {
            fromSingleRoutes.add(table.userDbAliasOfZone(zoneId).orElse(null));
        }
        assertEquals("单元全库 = 该单元各区单人路由的并集（同源）", fromSingleRoutes, fromUnit70);
        assertEquals(Arrays.asList("user_z4"), table.userDbAliasesOfUnit(71));
        assertEquals("不同单元互不串", false, fromUnit70.contains("user_z4"));
    }

    @Test
    public void unknownZoneAndUnitReturnEmpty() {
        UserDbRouteTable table = table(Collections.<Integer, String>emptyMap(),
                zoneIds(7), units(unit(70, 7)));

        assertFalse("未登记的区号", table.userDbAliasOfZone(999).isPresent());
        assertTrue("未登记的单元", table.userDbAliasesOfUnit(999).isEmpty());
    }

    @Test
    public void explicitAliasOverridesTheDefaultNaming() {
        Map<Integer, String> overrides = new LinkedHashMap<Integer, String>();
        overrides.put(7, "user_big");
        UserDbRouteTable table = table(overrides, zoneIds(7, 8), units(unit(70, 7, 8)));

        assertEquals("显式别名优先", "user_big", table.userDbAliasOfZone(7).orElse(null));
        assertEquals("没配的仍用默认命名", "user_z8", table.userDbAliasOfZone(8).orElse(null));
        assertEquals("单元列表用显式别名", Arrays.asList("user_big", "user_z8"),
                table.userDbAliasesOfUnit(70));
    }

    @Test
    public void zonesSharingAnExplicitAliasAppearOnceInTheUnitList() {
        Map<Integer, String> overrides = new LinkedHashMap<Integer, String>();
        overrides.put(7, "user_small");
        overrides.put(8, "user_small");
        UserDbRouteTable table = table(overrides, zoneIds(7, 8), units(unit(70, 7, 8)));

        assertEquals("同一个库只出现一次", Collections.singletonList("user_small"),
                table.userDbAliasesOfUnit(70));
    }

    @Test
    public void zoneListedOnlyByItsUnitIsStillRoutable() {
        // 单元里列了 5，但调用方忘了把它放进 allZoneIds —— 必须并集补齐，否则「两套说法」又出现
        UserDbRouteTable table = table(Collections.<Integer, String>emptyMap(),
                zoneIds(7), units(unit(70, 5, 7)));

        assertEquals("单元里出现的区号也要能单人路由", "user_z5", table.userDbAliasOfZone(5).orElse(null));
        assertEquals(Arrays.asList("user_z5", "user_z7"), table.userDbAliasesOfUnit(70));
    }

    @Test
    public void invalidInputsFailLoudly() {
        try {
            table(Collections.<Integer, String>emptyMap(), zoneIds(0), units(unit(70, 0)));
            fail("区号必须为正");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("区号必须为正"));
        }
        Map<Integer, String> blankAlias = new LinkedHashMap<Integer, String>();
        blankAlias.put(7, "   ");
        try {
            table(blankAlias, zoneIds(7), units(unit(70, 7)));
            fail("显式别名不能为空白");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("不能为空白"));
        }
        try {
            table(Collections.<Integer, String>emptyMap(), zoneIds(7), units(unit(70, 7)))
                    .userDbAliasOfUser(10_000_000L);
            fail("非法 userId 必须抛（seq=0 不是合法编码）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("ZoneUserIdCodec"));
        }
    }

    @Test
    public void emptyTableHasNoRoutes() {
        assertFalse(UserDbRouteTable.empty().userDbAliasOfZone(7).isPresent());
        assertTrue(UserDbRouteTable.empty().userDbAliasesOfUnit(70).isEmpty());
    }

    // ========== 夹具 ==========

    private static UserDbRouteTable table(Map<Integer, String> overrides, Set<Integer> zoneIds,
                                         Map<Integer, Set<Integer>> units) {
        return UserDbRouteTable.of(overrides, zoneIds, units);
    }

    private static Set<Integer> zoneIds(Integer... values) {
        return new LinkedHashSet<Integer>(Arrays.asList(values));
    }

    private static Map<Integer, Set<Integer>> units(Object... pairs) {
        Map<Integer, Set<Integer>> result = new LinkedHashMap<Integer, Set<Integer>>();
        for (Object pair : pairs) {
            UnitFixture unit = (UnitFixture) pair;
            result.put(unit.unitId, unit.zoneIds);
        }
        return result;
    }

    private static UnitFixture unit(int unitId, Integer... zoneIds) {
        return new UnitFixture(unitId, new LinkedHashSet<Integer>(Arrays.asList(zoneIds)));
    }

    private static final class UnitFixture {

        private final Integer unitId;
        private final Set<Integer> zoneIds;

        private UnitFixture(Integer unitId, Set<Integer> zoneIds) {
            this.unitId = unitId;
            this.zoneIds = zoneIds;
        }
    }
}
