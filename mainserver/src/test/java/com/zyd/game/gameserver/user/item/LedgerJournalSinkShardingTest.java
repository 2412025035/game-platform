package com.zyd.game.gameserver.user.item;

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
import com.zyd.game.gameserver.db.shard.ZoneUserShardRouter;
import com.zyd.game.gameserver.zone.config.UserDbRouteTable;
import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;
import com.zyd.game.misc.item.ItemType;

/**
 * {@link LedgerJournalSink} 的分片落库（纯逻辑：两个记账执行器冒充 {@code user_z7} / {@code user_z8}）。
 *
 * <h2>为什么值得单独测</h2>
 * 流水按用户回查（「这个人改过什么」）。若不同分片的行被合成一条语句写进其中一个库，
 * 另一个库就<b>永久缺一段流水</b>，而两边都不会报错 —— 只有对账时才发现。
 */
public class LedgerJournalSinkShardingTest {

    private static final long USER_ZONE7 = ZoneUserIdCodec.encode(7, 1);
    private static final long USER_ZONE8 = ZoneUserIdCodec.encode(8, 1);

    private RecordingShardExecutor zone7;
    private RecordingShardExecutor zone8;
    private LedgerJournalSink sink;

    @Before
    public void setUp() {
        zone7 = new RecordingShardExecutor("user_z7");
        zone8 = new RecordingShardExecutor("user_z8");
        Map<String, RecordingShardExecutor> executors = new LinkedHashMap<String, RecordingShardExecutor>();
        executors.put("user_z7", zone7);
        executors.put("user_z8", zone8);
        UserDbRouteTable table = routeTable();
        sink = new LedgerJournalSink(new ZoneUserShardRouter(() -> table, executors::get,
                "user_item_ledger"));
    }

    @Test
    public void mixedShardsNeverLeakIntoEachOther() {
        sink.write(List.of(
                row("c7", USER_ZONE7, 10L),
                row("c8", USER_ZONE8, 20L)));

        assertEquals("区 7 只有自己的一条语句", 1, zone7.updates().size());
        assertEquals("区 8 只有自己的一条语句", 1, zone8.updates().size());
        assertOnlyUserIds(zone7, USER_ZONE7);
        assertOnlyUserIds(zone8, USER_ZONE8);
    }

    @Test
    public void multipleUsersInTheSameShardShareOneStatement() {
        sink.write(List.of(
                row("c7a", USER_ZONE7, 1L),
                row("c7b", ZoneUserIdCodec.encode(7, 2), 2L)));

        assertEquals("同库同表合成一条语句", 1, zone7.updates().size());
        assertEquals("另一个分片一行都没有", 0, zone8.updates().size());
        // 一条语句 2 行：每行 13 个参数（含溢出四数与策略）
        assertEquals("两行的参数都要在", 26, zone7.updates().get(0).args().length);
    }

    private static void assertOnlyUserIds(RecordingShardExecutor executor, long expectedUserId) {
        for (RecordingShardExecutor.UpdateCall call : executor.updates()) {
            Object[] args = call.args();
            assertTrue("参数行数应是 13 的整数倍：" + args.length, args.length % 13 == 0);
            for (int i = 1; i < args.length; i += 13) {
                assertEquals("这条语句里只能有本分片的用户", expectedUserId,
                        ((Number) args[i]).longValue());
            }
        }
    }

    private static LedgerRow row(String commandId, long userId, long delta) {
        return LedgerRow.plain(commandId, userId, ItemType.CURRENCY, 1, delta,
                "digest-" + commandId, "test", 1_700_000_000_000L);
    }

    private static UserDbRouteTable routeTable() {
        Set<Integer> all = new LinkedHashSet<Integer>(Arrays.asList(7, 8));
        Map<Integer, Set<Integer>> units = new LinkedHashMap<Integer, Set<Integer>>();
        units.put(70, all);
        return UserDbRouteTable.of(Collections.<Integer, String>emptyMap(), all, units);
    }
}
