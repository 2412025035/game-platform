package com.zyd.game.gameserver.user.record;

import static org.junit.Assert.assertEquals;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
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
 * 用户登录/在线记录 DAO 的分片重载（纯逻辑：两个记账执行器冒充两个库）。
 *
 * <h2>为什么值得单独测</h2>
 * 这些记录表以前直接 {@code DbManager.getDbGroup("user").getDb(userId)}，与主数据
 * 是「两套取库入口」。这里钉住：单用户落自己的分片，批量写按目标分组。
 */
public class UserRecordDAORoutingTest {

    private static final long USER_ZONE7 = ZoneUserIdCodec.encode(7, 1);
    private static final long USER_ZONE8 = ZoneUserIdCodec.encode(8, 1);
    private static final Date DATE = new Date(1_700_000_000_000L);

    private RecordingShardExecutor zone7;
    private RecordingShardExecutor zone8;
    private RouteTableUserShardCatalog loginCatalog;
    private RouteTableUserShardCatalog onlineCatalog;

    @Before
    public void setUp() {
        zone7 = new RecordingShardExecutor("user_z7");
        zone8 = new RecordingShardExecutor("user_z8");
        Map<String, RecordingShardExecutor> executors = new LinkedHashMap<String, RecordingShardExecutor>();
        executors.put("user_z7", zone7);
        executors.put("user_z8", zone8);
        UserDbRouteTable table = routeTable();
        loginCatalog = new RouteTableUserShardCatalog(() -> table, executors::get, "userloginrecord");
        onlineCatalog = new RouteTableUserShardCatalog(() -> table, executors::get, "useronlinerecord");
    }

    @Test
    public void loginRecordReadsAndWritesUseTheOwnersShard() {
        UserLoginRecordDAO.selectUserLoginRecord(loginCatalog, USER_ZONE7);
        UserLoginRecordDAO.insertOrUpdateUserLoginRecord(loginCatalog, USER_ZONE8, 1, 1L);

        assertEquals(1, zone7.queries().size());
        assertEquals(0, zone7.updates().size());
        assertEquals(0, zone8.queries().size());
        assertEquals(1, zone8.updates().size());
    }

    @Test
    public void onlineRecordReadsUseTheOwnersShard() {
        UserOnlineRecordDAO.selectUserOnlineSeconds(onlineCatalog, USER_ZONE7, DATE);
        UserOnlineRecordDAO.selectUserLastOnlineDate(onlineCatalog, USER_ZONE8, DATE);

        assertEquals(1, zone7.queries().size());
        assertEquals(1, zone8.queries().size());
    }

    @Test
    public void onlineRecordBatchWritesAreGroupedByShard() {
        UserOnlineRecordDAO.increaseLoginCount(onlineCatalog, Arrays.asList(USER_ZONE7, USER_ZONE8), DATE);

        assertEquals("7 服一条批量写", 1, zone7.updates().size());
        assertEquals("8 服一条批量写", 1, zone8.updates().size());
    }

    @Test
    public void onlineRecordListWritesGoToTheOwnersShard() {
        List<UserOnlineRecordDAO.OnlineRecord> rows =
                Collections.singletonList(new UserOnlineRecordDAO.OnlineRecord(DATE, 10));
        UserOnlineRecordDAO.insertOrUpdateUserOnlineRecord(onlineCatalog, USER_ZONE7, rows);

        assertEquals(1, zone7.updates().size());
        assertEquals(0, zone8.updates().size());
    }

    private static UserDbRouteTable routeTable() {
        Set<Integer> all = new LinkedHashSet<Integer>(Arrays.asList(7, 8));
        Map<Integer, Set<Integer>> units = new LinkedHashMap<Integer, Set<Integer>>();
        units.put(70, all);
        return UserDbRouteTable.of(Collections.<Integer, String>emptyMap(), all, units);
    }
}
