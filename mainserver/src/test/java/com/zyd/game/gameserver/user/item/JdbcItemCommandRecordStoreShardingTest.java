package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
import com.zyd.game.gameserver.db.shard.ZoneUserShardRouter;
import com.zyd.game.gameserver.zone.config.UserDbRouteTable;
import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;

/**
 * {@link JdbcItemCommandRecordStore} 的分片判重（纯逻辑：两个记账执行器冒充两个库）。
 *
 * <h2>为什么值得单独测</h2>
 * 判重是「同一条命令只产生一次资产结果」的唯一依据。若 {@code find} 忽略 {@code userId}
 * 去查固定库，会出现两种都不会报错的错误：
 * <ul>
 *   <li><b>漏判</b>：命令记在别的分片，查不到 → 同一条命令被重放，物品加两次；</li>
 *   <li><b>误判</b>：查到另一个用户的同名命令 → 直接返回别人的结果，资产悄悄少发。</li>
 * </ul>
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code find} 改成忽略 {@code userId}、固定查 {@code user_z7} →
 * {@link #findIsIsolatedBetweenShards()} 红（8 服玩家会「查到」7 服那条记录）。
 */
public class JdbcItemCommandRecordStoreShardingTest {

    private static final long USER_ZONE7 = ZoneUserIdCodec.encode(7, 1);
    private static final long USER_ZONE8 = ZoneUserIdCodec.encode(8, 1);

    private RecordingShardExecutor zone7;
    private RecordingShardExecutor zone8;
    private JdbcItemCommandRecordStore store;

    @Before
    public void setUp() {
        zone7 = new RecordingShardExecutor("user_z7");
        zone8 = new RecordingShardExecutor("user_z8");
        Map<String, RecordingShardExecutor> executors = new LinkedHashMap<String, RecordingShardExecutor>();
        executors.put("user_z7", zone7);
        executors.put("user_z8", zone8);
        UserDbRouteTable table = routeTable();
        store = new JdbcItemCommandRecordStore(new ZoneUserShardRouter(() -> table, executors::get,
                "user_item_command"));
    }

    @Test
    public void findIsIsolatedBetweenShards() {
        // 7 服的库里有一条 c1（模拟「这条命令在 7 服执行过」）
        zone7.seedCommandRow("c1", USER_ZONE7, "digest-a", "SUCCESS", 1L);

        assertTrue("7 服玩家查得到自己的记录", store.find(USER_ZONE7, "c1").isPresent());
        assertFalse("8 服玩家查不到别人的记录（不同分片）", store.find(USER_ZONE8, "c1").isPresent());
        assertEquals("7 服那次查询走的是 user_z7", 1, zone7.queries().size());
        assertEquals("8 服那次查询走的是 user_z8", 1, zone8.queries().size());
    }

    @Test
    public void saveAllKeepsEachShardToItsOwnRows() {
        store.saveAll(List.of(
                record("c7", USER_ZONE7),
                record("c8", USER_ZONE8)));

        assertEquals("区 7 只有自己的一行", 1, zone7.updates().size());
        assertEquals("区 8 只有自己的一行", 1, zone8.updates().size());
        assertOnlyUserIds(zone7, USER_ZONE7);
        assertOnlyUserIds(zone8, USER_ZONE8);
    }

    @Test
    public void sameShardRecordsShareOneStatement() {
        store.saveAll(List.of(
                record("c7a", USER_ZONE7),
                record("c7b", ZoneUserIdCodec.encode(7, 2))));

        assertEquals("同库同表合成一条语句", 1, zone7.updates().size());
        assertEquals(0, zone8.updates().size());
        assertEquals("两行各 7 个参数", 14, zone7.updates().get(0).args().length);
    }

    private static void assertOnlyUserIds(RecordingShardExecutor executor, long expectedUserId) {
        for (RecordingShardExecutor.UpdateCall call : executor.updates()) {
            Object[] args = call.args();
            assertTrue("参数行数应是 7 的整数倍：" + args.length, args.length % 7 == 0);
            for (int i = 1; i < args.length; i += 7) {
                assertEquals("这条语句里只能有本分片的用户", expectedUserId, ((Number) args[i]).longValue());
            }
        }
    }

    private static ItemCommandRecordStore.Record record(String commandId, long userId) {
        return new ItemCommandRecordStore.Record(commandId, userId, "digest-" + commandId, "SUCCESS", 1L, "", "");
    }

    private static UserDbRouteTable routeTable() {
        Set<Integer> all = new LinkedHashSet<Integer>(Arrays.asList(7, 8));
        Map<Integer, Set<Integer>> units = new LinkedHashMap<Integer, Set<Integer>>();
        units.put(70, all);
        return UserDbRouteTable.of(Collections.<Integer, String>emptyMap(), all, units);
    }
}
