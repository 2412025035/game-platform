package com.zyd.game.gameserver.db.shard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.gameserver.zone.config.UserDbRouteTable;
import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * {@link ZoneUserShardRouter} 的口径（纯逻辑，不连库）。
 *
 * <h2>为什么值得单独测</h2>
 * 它是「玩家资产落哪个库」的唯一入口，错了只有两种表现，都不会抛异常：
 * <ul>
 *   <li><b>路由到错的库</b>：余额读到 0、写进别的库，两边日志都正常；</li>
 *   <li><b>热更后还用旧表</b>：新开区玩家查不到库，而进程看起来一切正常。</li>
 * </ul>
 * 另外「同服多玩家返回同一目标」是批量落库能聚合的前提，也要钉住。
 *
 * <h2>敏感性（1:1）</h2>
 * 把构造期取表改成「构造时取一次存字段」（不再每次调 supplier）→
 * {@link #hotReloadTakesEffectImmediately()} 红。
 */
public class ZoneUserShardRouterTest {

    private static final long USER_ZONE7 = ZoneUserIdCodec.encode(7, 123);
    private static final long USER_ZONE8 = ZoneUserIdCodec.encode(8, 1);
    private static final long USER_ZONE7_ANOTHER = ZoneUserIdCodec.encode(7, 124);

    private final Map<String, RecordingShardExecutor> executors = new LinkedHashMap<String, RecordingShardExecutor>();

    private final AtomicReference<UserDbRouteTable> routeTable =
            new AtomicReference<UserDbRouteTable>(routeTable(7, 8));

    private ZoneUserShardRouter router;

    @Before
    public void setUp() {
        executors.put("user_z7", new RecordingShardExecutor("user_z7"));
        executors.put("user_z8", new RecordingShardExecutor("user_z8"));
        router = new ZoneUserShardRouter(routeTable::get, this::executorOf, "user_item");
    }

    @Test
    public void routesByZonePrefix() {
        assertEquals("7 服玩家 → user_z7.user_item", "user_z7.user_item", router.targetOf(USER_ZONE7));
        assertEquals("8 服玩家 → user_z8.user_item", "user_z8.user_item", router.targetOf(USER_ZONE8));
    }

    @Test
    public void sameZoneUsersShareOneTargetSoBatchesCanAggregate() {
        assertEquals("同一分片的所有用户必须解析到同一个标识（否则一条本可合并的语句被拆成 N 条）",
                router.targetOf(USER_ZONE7), router.targetOf(USER_ZONE7_ANOTHER));
    }

    @Test
    public void databaseForReturnsTheSharedExecutor() {
        SqlExecutor executor = router.databaseFor(router.targetOf(USER_ZONE7));

        assertSame("同一目标每次返回同一个数据层", executors.get("user_z7"), executor);
    }

    @Test
    public void unknownZoneFailsLoudlyWithUserIdAndZoneId() {
        long orphan = ZoneUserIdCodec.encode(999, 1);

        try {
            router.targetOf(orphan);
            fail("未登记的区号必须抛，不能回落默认库");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带 userId：" + expected.getMessage(), expected.getMessage().contains("userId=" + orphan));
            assertTrue("消息要带 originZoneId：" + expected.getMessage(), expected.getMessage().contains("originZoneId=999"));
        }
    }

    @Test
    public void hotReloadTakesEffectImmediately() {
        assertEquals("user_z7.user_item", router.targetOf(USER_ZONE7));

        // 热更：7 服改由 user_z8 那个库承载（模拟「迁库」）
        Map<Integer, String> overrides = new LinkedHashMap<Integer, String>();
        overrides.put(7, "user_z8");
        Map<Integer, Set<Integer>> units = new LinkedHashMap<Integer, Set<Integer>>();
        units.put(70, new LinkedHashSet<Integer>(Arrays.asList(7, 8)));
        routeTable.set(UserDbRouteTable.of(overrides,
                new LinkedHashSet<Integer>(Arrays.asList(7, 8)), units));

        assertEquals("热更后立刻用新表", "user_z8.user_item", router.targetOf(USER_ZONE7));
    }

    @Test
    public void malformedTableNameIsRejected() {
        try {
            new ZoneUserShardRouter(routeTable::get, this::executorOf, "User_Item");
            fail("表名必须全小写下划线（云 RDS 大小写敏感实例会找不到表）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("User_Item"));
        }
    }

    @Test
    public void malformedTargetIdIsRejected() {
        try {
            router.databaseFor("user_z7");
            fail("目标标识里没有库别名必须抛");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("user_z7"));
        }
    }

    private SqlExecutor executorOf(String alias) {
        return executors.get(alias);
    }

    private static UserDbRouteTable routeTable(Integer... zoneIds) {
        Set<Integer> all = new LinkedHashSet<Integer>(Arrays.asList(zoneIds));
        Map<Integer, Set<Integer>> units = new LinkedHashMap<Integer, Set<Integer>>();
        units.put(70, new LinkedHashSet<Integer>(Arrays.asList(zoneIds)));
        return UserDbRouteTable.of(Collections.<Integer, String>emptyMap(), all, units);
    }
}
