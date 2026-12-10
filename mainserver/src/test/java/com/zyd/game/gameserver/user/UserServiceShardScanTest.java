package com.zyd.game.gameserver.user;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.gameserver.db.shard.RecordingShardExecutor;
import com.zyd.game.gameserver.db.shard.RouteTableUserShardCatalog;
import com.zyd.game.gameserver.zone.config.UserDbRouteTable;
import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;

/**
 * {@link UserService} 的全分片扫描（纯逻辑：两个记账执行器冒充两个库）。
 *
 * <h2>为什么值得单独测</h2>
 * 这两个扫描以前只接收一个 {@code Db}，调用方自己遍历库组；遍历漏一个分片不会抛异常，
 * 只会让结果偏小。这里钉住「按 {@code targetIdsOfUnit} 逐个分片查」。
 */
public class UserServiceShardScanTest {

    private static final long USER_ZONE7 = ZoneUserIdCodec.encode(7, 1);
    private static final long USER_ZONE8 = ZoneUserIdCodec.encode(8, 1);
    private static final long USER_ZONE9 = ZoneUserIdCodec.encode(9, 1);

    private RecordingShardExecutor zone7;
    private RecordingShardExecutor zone8;
    private RecordingShardExecutor zone9;
    private RouteTableUserShardCatalog catalog;

    @Before
    public void setUp() {
        zone7 = new RecordingShardExecutor("user_z7");
        zone8 = new RecordingShardExecutor("user_z8");
        zone9 = new RecordingShardExecutor("user_z9");
        Map<String, RecordingShardExecutor> executors = new LinkedHashMap<String, RecordingShardExecutor>();
        executors.put("user_z7", zone7);
        executors.put("user_z8", zone8);
        executors.put("user_z9", zone9);
        UserDbRouteTable table = routeTable();
        catalog = new RouteTableUserShardCatalog(() -> table, executors::get, "UserData");
    }

    @Test
    public void selectOnLineScansEveryShardOfTheUnit() {
        List<Long> result = UserService.selectOnLineUserWithNotStrict(catalog, 70);

        assertTrue(result.isEmpty());
        assertEquals("单元 70 的两个分片各查一次", 1, zone7.queries().size());
        assertEquals(1, zone8.queries().size());
        assertEquals("别的单元不能扫", 0, zone9.queries().size());
    }

    @Test
    public void unknownUnitTouchesNoShard() {
        List<Long> result = UserService.selectOnLineUserWithNotStrict(catalog, 99);

        assertTrue(result.isEmpty());
        assertEquals(0, zone7.queries().size() + zone8.queries().size() + zone9.queries().size());
    }

    private static UserDbRouteTable routeTable() {
        Set<Integer> all = new LinkedHashSet<Integer>(Arrays.asList(7, 8, 9));
        Map<Integer, Set<Integer>> units = new LinkedHashMap<Integer, Set<Integer>>();
        units.put(70, new LinkedHashSet<Integer>(Arrays.asList(7, 8)));
        units.put(71, new LinkedHashSet<Integer>(Collections.singletonList(9)));
        return UserDbRouteTable.of(Collections.<Integer, String>emptyMap(), all, units);
    }
}
