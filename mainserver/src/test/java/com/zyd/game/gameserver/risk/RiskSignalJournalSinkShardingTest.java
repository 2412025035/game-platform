package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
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
import com.zyd.game.risk.CommandType;
import com.zyd.game.risk.RiskSignalResult;

/**
 * {@link RiskSignalJournalSink} 的分片落库（纯逻辑：两个记账执行器冒充 {@code user_z7} / {@code user_z8}）。
 *
 * <p>信号按玩家回查。若不同分片的行被合成一条语句写进其中一个库，另一个库就永久缺一段数据，
 * 而两边都不会报错。
 */
public class RiskSignalJournalSinkShardingTest {

    private static final long USER_ZONE7 = ZoneUserIdCodec.encode(7, 1);
    private static final long USER_ZONE8 = ZoneUserIdCodec.encode(8, 1);

    private RecordingShardExecutor zone7;
    private RecordingShardExecutor zone8;
    private RiskSignalJournalSink sink;

    @Before
    public void setUp() {
        zone7 = new RecordingShardExecutor("user_z7");
        zone8 = new RecordingShardExecutor("user_z8");
        Map<String, RecordingShardExecutor> executors = new LinkedHashMap<>();
        executors.put("user_z7", zone7);
        executors.put("user_z8", zone8);
        UserDbRouteTable table = routeTable();
        sink = new RiskSignalJournalSink(new ZoneUserShardRouter(() -> table, executors::get,
                "risk_signal_log"));
    }

    @Test
    public void mixedShardsNeverLeakIntoEachOther() {
        sink.write(List.of(row(USER_ZONE7, 1L), row(USER_ZONE8, 1L)));

        assertEquals(1, zone7.updates().size());
        assertEquals(1, zone8.updates().size());
        assertOnlyUserIds(zone7, USER_ZONE7);
        assertOnlyUserIds(zone8, USER_ZONE8);
    }

    @Test
    public void multipleUsersInTheSameShardShareOneStatement() {
        sink.write(List.of(row(USER_ZONE7, 1L), row(ZoneUserIdCodec.encode(7, 2), 2L)));

        assertEquals("同库同表合成一条语句", 1, zone7.updates().size());
        assertEquals(0, zone8.updates().size());
        // 一条语句 2 行：每行 8 个参数。
        assertEquals(16, zone7.updates().get(0).args().length);
    }

    @Test
    public void writeIsIdempotentByPrimaryKey() {
        sink.write(List.of(row(USER_ZONE7, 1L)));
        String sql = zone7.updates().get(0).sql();
        assertTrue("重复行必须是空操作，而不是报错或写两行：" + sql,
                sql.contains("ON DUPLICATE KEY UPDATE"));
    }

    @Test
    public void emptyBatchWritesNothing() {
        sink.write(Collections.emptyList());
        assertTrue(zone7.updates().isEmpty());
        assertTrue(zone8.updates().isEmpty());
    }

    @Test
    public void parameterOrderMatchesColumnList() {
        sink.write(List.of(new RiskSignal(USER_ZONE7, 42L, "90_2_2", CommandType.VALUE, 7L,
                1_700_000_000_000L, 823L, RiskSignalResult.GATE_REJECTED)));
        Object[] args = zone7.updates().get(0).args();
        String sql = zone7.updates().get(0).sql();
        // 列顺序：UserId, ServerTsMs, Seq, Cmd, AccountId, CommandType, IntervalMs, ResultCode
        assertTrue(sql.indexOf("UserId") < sql.indexOf("ServerTsMs"));
        assertTrue(sql.indexOf("ServerTsMs") < sql.indexOf("Seq"));
        assertEquals(USER_ZONE7, args[0]);
        assertEquals(1_700_000_000_000L, args[1]);
        assertEquals(7L, args[2]);
        assertEquals("90_2_2", args[3]);
        assertEquals(42L, args[4]);
        assertEquals("VALUE", args[5]);
        assertEquals(823L, args[6]);
        assertEquals("GATE_REJECTED", args[7]);
    }

    private static void assertOnlyUserIds(RecordingShardExecutor executor, long expectedUserId) {
        for (RecordingShardExecutor.UpdateCall call : executor.updates()) {
            Object[] args = call.args();
            assertEquals("参数行数应是 8 的整数倍：" + args.length, 0, args.length % 8);
            for (int i = 0; i < args.length; i += 8) {
                assertEquals("这条语句里只能有本分片的用户", expectedUserId,
                        ((Number) args[i]).longValue());
            }
        }
    }

    private static RiskSignal row(long userId, long seq) {
        return new RiskSignal(userId, 0L, "0_3", CommandType.GAMEPLAY, seq,
                1_700_000_000_000L + seq, -1L, RiskSignalResult.ALLOWED);
    }

    private static UserDbRouteTable routeTable() {
        Set<Integer> all = new LinkedHashSet<>(Arrays.asList(7, 8));
        Map<Integer, Set<Integer>> units = new LinkedHashMap<>();
        units.put(70, all);
        return UserDbRouteTable.of(Collections.emptyMap(), all, units);
    }
}
