package com.zyd.game.gameserver.user;

import static org.junit.Assert.assertEquals;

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
 * {@link UserDAO} 的分片重载（纯逻辑：两个记账执行器冒充两个库）。
 *
 * <h2>为什么值得单独测</h2>
 * {@code UserDAO} 的旧方法在方法体里直接 {@code DbManager.getDbGroup("user").getDb(...)}，
 * 调用方无法注入路由、也无法在用例里验证「这条 SQL 去了哪个库」。
 * 这里钉住新增的 {@code router} 重载：单用户落自己的分片，跨分片的批量查询必须逐分片查。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code selectUserDatas(router, list)} 改回「只取第一个用户的库」→
 * {@link #selectUserDatasQueriesEveryShard()} 红（8 服的库没被查）。
 */
public class UserDAORoutingTest {

    private static final long USER_ZONE7 = ZoneUserIdCodec.encode(7, 1);
    private static final long USER_ZONE8 = ZoneUserIdCodec.encode(8, 1);

    private RecordingShardExecutor zone7;
    private RecordingShardExecutor zone8;
    private RouteTableUserShardCatalog catalog;

    @Before
    public void setUp() {
        zone7 = new RecordingShardExecutor("user_z7");
        zone8 = new RecordingShardExecutor("user_z8");
        Map<String, RecordingShardExecutor> executors = new LinkedHashMap<String, RecordingShardExecutor>();
        executors.put("user_z7", zone7);
        executors.put("user_z8", zone8);
        UserDbRouteTable table = routeTable();
        catalog = new RouteTableUserShardCatalog(() -> table, executors::get, "userdata");
    }

    @Test
    public void selectUserDataGoesToTheOwnersShard() {
        UserDAO.selectUserData(catalog, USER_ZONE7);

        assertEquals(1, zone7.queries().size());
        assertEquals("8 服的库没被碰", 0, zone8.queries().size());
    }

    @Test
    public void selectUserDatasQueriesEveryShard() {
        UserDAO.selectUserDatas(catalog, Arrays.asList(USER_ZONE7, USER_ZONE8));

        assertEquals("7 服的那部分走 user_z7", 1, zone7.queries().size());
        assertEquals("8 服的那部分走 user_z8", 1, zone8.queries().size());
    }

    @Test
    public void writesGoToTheOwnersShard() {
        UserDAO.insertUserData(catalog, USER_ZONE7, 100L, 7);
        UserDAO.updateUserDate(catalog, USER_ZONE8, "id-card");

        assertEquals("7 服的写入只落 user_z7", 1, zone7.updates().size());
        assertEquals("8 服的写入只落 user_z8", 1, zone8.updates().size());
    }

    @Test
    public void emptyBatchDoesNotTouchAnyShard() {
        List<UserData> result = UserDAO.selectUserDatas(catalog, Collections.<Long>emptyList());

        assertEquals(0, result.size());
        assertEquals(0, zone7.queries().size() + zone8.queries().size());
    }

    private static UserDbRouteTable routeTable() {
        Set<Integer> all = new LinkedHashSet<Integer>(Arrays.asList(7, 8));
        Map<Integer, Set<Integer>> units = new LinkedHashMap<Integer, Set<Integer>>();
        units.put(70, all);
        return UserDbRouteTable.of(Collections.<Integer, String>emptyMap(), all, units);
    }
}
