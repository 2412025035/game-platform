package com.zyd.game.gameserver.user.playstate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.gameserver.db.shard.RecordingShardExecutor;
import com.zyd.game.gameserver.db.shard.RouteTableUserShardCatalog;
import com.zyd.game.gameserver.zone.config.UserDbRouteTable;
import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;

/**
 * {@link JdbcPlayStateRowSource} 的分片路由（纯逻辑：两个记账执行器冒充两个库）。
 *
 * <h2>为什么值得单独测</h2>
 * 封禁/禁言状态按玩家分片。路由错了的表现是「这个人在 A 服被禁言，换到 B 服又能说话」，
 * 不会抛异常。这里钉住「查询只落在所有者所在的分片」，并确认它没有回到
 * {@code DbGroup.getDb} 的老路径。
 */
public class JdbcPlayStateRowSourceShardingTest {

    private static final long USER_ZONE7 = ZoneUserIdCodec.encode(7, 1);
    private static final long USER_ZONE8 = ZoneUserIdCodec.encode(8, 1);

    private RecordingShardExecutor zone7;
    private RecordingShardExecutor zone8;
    private JdbcPlayStateRowSource source;

    @Before
    public void setUp() {
        zone7 = new RecordingShardExecutor("user_z7");
        zone8 = new RecordingShardExecutor("user_z8");
        Map<String, RecordingShardExecutor> executors = new LinkedHashMap<String, RecordingShardExecutor>();
        executors.put("user_z7", zone7);
        executors.put("user_z8", zone8);
        UserDbRouteTable table = routeTable();
        source = new JdbcPlayStateRowSource(
                new RouteTableUserShardCatalog(() -> table, executors::get, "UserPlayState"));
    }

    @Test
    public void selectGoesToTheOwnersShard() {
        source.select(USER_ZONE7);

        assertEquals("7 服玩家只查 user_z7", 1, zone7.queries().size());
        assertEquals("8 服的库没被碰", 0, zone8.queries().size());
        assertTrue("SQL 要查 UserPlayState：" + zone7.queries().get(0).sql(),
                zone7.queries().get(0).sql().contains("UserPlayState"));
        assertTrue("SQL 要带 UserId 条件：" + zone7.queries().get(0).sql(),
                zone7.queries().get(0).sql().contains("UserId"));
    }

    @Test
    public void differentUsersGoToTheirOwnShards() {
        source.select(USER_ZONE7);
        source.select(USER_ZONE8);

        assertEquals(1, zone7.queries().size());
        assertEquals(1, zone8.queries().size());
    }

    @Test
    public void sameShardReusesTheSameExecutor() {
        source.select(USER_ZONE7);
        source.select(ZoneUserIdCodec.encode(7, 2));

        assertEquals("同一个分片复用同一个执行器（目标标识稳定）", 2, zone7.queries().size());
        assertEquals(0, zone8.queries().size());
    }

    private static UserDbRouteTable routeTable() {
        Set<Integer> all = new LinkedHashSet<Integer>(Arrays.asList(7, 8));
        Map<Integer, Set<Integer>> units = new LinkedHashMap<Integer, Set<Integer>>();
        units.put(70, all);
        return UserDbRouteTable.of(Collections.<Integer, String>emptyMap(), all, units);
    }
}
