package com.zyd.game.gameserver.db.shard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.Test;

import com.zyd.game.gameserver.zone.InMemorySqlExecutor;
import com.zyd.game.gameserver.zone.config.UserDbRouteTable;
import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * {@link RouteTableUserShardCatalog} 的口径（纯逻辑，不需要真实库）。
 *
 * <h2>为什么值得单独测</h2>
 * 全量扫描（离线统计、按时间筛在线用户）与单用户读写必须<b>同源</b>：
 * 扫到了单人不会用的库，或漏掉一个区，都不会抛异常，只会让结果偏大/偏小。
 * 这里钉住三件事：单元列表、全量列表、以及它们与 {@code targetOf} 来自同一张表。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link RouteTableUserShardCatalog#targetIdsOfUnit(int)} 改成返回全部目标 →
 * {@link #targetIdsOfUnitListsOnlyThatUnitsShards()} 红（单元 70 会多出 9 服的库）。
 */
public class RouteTableUserShardCatalogTest {

    private static final long USER_ZONE7 = ZoneUserIdCodec.encode(7, 1);
    private static final long USER_ZONE8 = ZoneUserIdCodec.encode(8, 1);
    private static final long USER_ZONE9 = ZoneUserIdCodec.encode(9, 1);

    @Test
    public void targetOfUsesTheSameTableAsSingleUserRouting() {
        RouteTableUserShardCatalog catalog = catalog(routeTable());

        assertEquals("user_z7.userdata", catalog.targetOf(USER_ZONE7));
        assertEquals("user_z8.userdata", catalog.targetOf(USER_ZONE8));
        assertEquals("user_z9.userdata", catalog.targetOf(USER_ZONE9));
    }

    @Test
    public void targetIdsOfUnitListsOnlyThatUnitsShards() {
        RouteTableUserShardCatalog catalog = catalog(routeTable());

        assertEquals(Arrays.asList("user_z7.userdata", "user_z8.userdata"), catalog.targetIdsOfUnit(70));
        assertEquals(Collections.singletonList("user_z9.userdata"), catalog.targetIdsOfUnit(71));
        assertTrue("未登记的单元必须是空列表，不能回落到全部库", catalog.targetIdsOfUnit(99).isEmpty());
    }

    @Test
    public void allTargetIdsIsTheUnionOfSingleUserRouting() {
        RouteTableUserShardCatalog catalog = catalog(routeTable());

        assertEquals(Arrays.asList("user_z7.userdata", "user_z8.userdata", "user_z9.userdata"),
                catalog.allTargetIds());
        assertEquals("默认目标取排序后的第一个", "user_z7.userdata", catalog.defaultTargetId());
    }

    @Test
    public void databaseForResolvesTheAliasAndRejectsUnknownOnes() {
        Map<String, SqlExecutor> byAlias = new LinkedHashMap<String, SqlExecutor>();
        byAlias.put("user_z7", new InMemorySqlExecutor("user_z7"));
        RouteTableUserShardCatalog catalog = new RouteTableUserShardCatalog(
                RouteTableUserShardCatalogTest::routeTable, lookup(byAlias), "userdata");

        assertSame(byAlias.get("user_z7"), catalog.databaseFor("user_z7.userdata"));

        try {
            catalog.databaseFor("user_z99.userdata");
            fail("没登记的库别名必须抛，不能返回 null");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("user_z99"));
        }
    }

    @Test
    public void unknownUserIsRejectedInsteadOfFallingBack() {
        RouteTableUserShardCatalog catalog = catalog(routeTable());
        long unknown = ZoneUserIdCodec.encode(99, 1);

        try {
            catalog.targetOf(unknown);
            fail("未登记区号必须抛，绝不能回落到默认库");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带 userId：" + expected.getMessage(),
                    expected.getMessage().contains(String.valueOf(unknown)));
        }
    }

    @Test
    public void hotReloadReplacesTheRouteTable() {
        UserDbRouteTable before = routeTable(Collections.singletonMap(7, "user_old"));
        UserDbRouteTable after = routeTable(Collections.singletonMap(7, "user_new"));
        AtomicReference<UserDbRouteTable> current = new AtomicReference<UserDbRouteTable>(before);
        RouteTableUserShardCatalog catalog = new RouteTableUserShardCatalog(
                current::get, lookup(executors("user_old", "user_new")), "userdata");

        assertEquals("user_old.userdata", catalog.targetOf(USER_ZONE7));
        current.set(after);
        assertEquals("热更换表后必须立刻生效", "user_new.userdata", catalog.targetOf(USER_ZONE7));
    }

    @Test
    public void emptyRouteTableIsRejected() {
        RouteTableUserShardCatalog catalog = new RouteTableUserShardCatalog(
                UserDbRouteTable::empty, lookup(executors()), "userdata");

        try {
            catalog.defaultTargetId();
            fail("空路由表没有默认目标，必须抛");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("userdata"));
        }
    }

    // ------------------------------------------------------------------ 夹具

    private static RouteTableUserShardCatalog catalog(UserDbRouteTable table) {
        return new RouteTableUserShardCatalog(() -> table, lookup(executors(
                "user_z7", "user_z8", "user_z9")), "userdata");
    }

    private static UserDbRouteTable routeTable() {
        return routeTable(Collections.<Integer, String>emptyMap());
    }

    private static UserDbRouteTable routeTable(Map<Integer, String> overrides) {
        Set<Integer> all = new LinkedHashSet<Integer>(Arrays.asList(7, 8, 9));
        Map<Integer, Set<Integer>> units = new LinkedHashMap<Integer, Set<Integer>>();
        units.put(70, new LinkedHashSet<Integer>(Arrays.asList(7, 8)));
        units.put(71, new LinkedHashSet<Integer>(Collections.singletonList(9)));
        return UserDbRouteTable.of(overrides, all, units);
    }

    private static Map<String, SqlExecutor> executors(String... aliases) {
        Map<String, SqlExecutor> byAlias = new LinkedHashMap<String, SqlExecutor>();
        for (String alias : aliases) {
            byAlias.put(alias, new InMemorySqlExecutor(alias));
        }
        return byAlias;
    }

    private static Function<String, SqlExecutor> lookup(Map<String, SqlExecutor> byAlias) {
        return alias -> byAlias.get(alias);
    }
}
