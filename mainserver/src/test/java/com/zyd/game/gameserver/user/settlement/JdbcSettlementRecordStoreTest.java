package com.zyd.game.gameserver.user.settlement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import org.junit.Test;

import com.zyd.game.gameserver.db.shard.ShardRouter;
import com.zyd.game.jdbc.DataAccessException;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * {@link JdbcSettlementRecordStore} 的分片与冲突映射（纯逻辑：假执行器冒充两个库）。
 *
 * <h2>为什么值得单独测</h2>
 * 判重是「同一局同一个人只加一次分」的唯一依据。若 {@code find} 忽略 {@code userId}
 * 去查固定库，会出现两种都不会报错的错误：漏判（重投再加一次分）与误判（把别人的记录当成自己的，
 * 于是这一局静默不加分）。另外，唯一键冲突必须被翻译成 {@link SettlementRecordConflictException}，
 * 否则服务层看不到「并发重复」而把它当成普通失败。
 */
public class JdbcSettlementRecordStoreTest {

    private final FakeShard zone7 = new FakeShard();
    private final FakeShard zone8 = new FakeShard();

    private final JdbcSettlementRecordStore store = new JdbcSettlementRecordStore(new ShardRouter() {
        @Override
        public String targetOf(long shardKey) {
            return "user_z" + (shardKey % 2 == 0 ? 8 : 7) + ".user_settlement";
        }

        @Override
        public SqlExecutor databaseFor(String targetId) {
            return targetId.startsWith("user_z7") ? zone7 : zone8;
        }
    });

    private static SettlementRecordStore.Record record(long userId) {
        return new SettlementRecordStore.Record("room-1#1", userId, "room-1", "doudizhu", 0, 30L, 1L);
    }

    @Test
    public void findIsIsolatedBetweenShards() {
        zone7.row = Optional.of(record(101L));

        assertTrue("7 服玩家查得到自己的记录", store.find(101L, "room-1#1").isPresent());
        assertEquals("8 服玩家查不到别人的记录（不同分片）", Optional.empty(), store.find(102L, "room-1#1"));
        assertEquals(1, zone7.queries.size());
        assertEquals(1, zone8.queries.size());
    }

    @Test
    public void findPassesUserIdAndRoundId() {
        zone7.row = Optional.of(record(101L));

        store.find(101L, "room-1#1");

        Object[] args = zone7.queries.get(0);
        assertEquals("查询必须同时带分片键与幂等键", 101L, args[0]);
        assertEquals("room-1#1", args[1]);
    }

    @Test
    public void saveGoesToOwningShardWithAllColumns() {
        store.save(record(101L));

        assertEquals(1, zone7.updates.size());
        assertEquals(0, zone8.updates.size());
        Object[] args = zone7.updates.get(0);
        assertEquals(7, args.length);
        assertEquals(101L, args[1]);
    }

    @Test
    public void blankRoundIdIsRejectedBeforeRouting() {
        assertThrows(IllegalArgumentException.class, () -> store.find(101L, " "));
        assertEquals("参数非法不该先建池 / 先查库", 0, zone7.queries.size());
    }

    @Test
    public void duplicateKeyBecomesConflictException() {
        zone7.failWith = new DataAccessException("Duplicate entry", "INSERT ...", "23000", 1062, null);

        SettlementRecordConflictException conflict = assertThrows(SettlementRecordConflictException.class,
                () -> store.save(record(101L)));
        assertEquals("room-1#1", conflict.roundId());
        assertEquals(101L, conflict.userId());
        assertTrue("消息里要带上分片目标，排障时不必再查路由", conflict.getMessage().contains("user_z7"));
    }

    @Test
    public void duplicateKeyWrappedInAnotherExceptionIsStillDetected() {
        zone7.failWith = new IllegalStateException("executor wrapper",
                new DataAccessException("Duplicate entry", "INSERT ...", "23000", 1062, null));

        assertThrows(SettlementRecordConflictException.class, () -> store.save(record(101L)));
    }

    @Test
    public void otherFailuresPropagateUnchanged() {
        DataAccessException timeout = new DataAccessException("timeout", "INSERT ...", "HY000", 1205, null);
        zone7.failWith = timeout;

        assertEquals("只有唯一键冲突才能被当成「已入账过」：其它失败必须原样上抛",
                timeout, assertThrows(DataAccessException.class, () -> store.save(record(101L))));
    }

    /** 假执行器：记录 SQL 参数，可注入一行查询结果与一次写失败。 */
    private static final class FakeShard implements SqlExecutor {
        private final List<Object[]> queries = new ArrayList<>();
        private final List<Object[]> updates = new ArrayList<>();
        private Optional<SettlementRecordStore.Record> row = Optional.empty();
        private RuntimeException failWith;

        @Override
        public <T> List<T> query(String sql, com.zyd.game.jdbc.RowMapper<T> mapper, Object... args) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> Optional<T> queryOne(String sql, com.zyd.game.jdbc.RowMapper<T> mapper, Object... args) {
            queries.add(args);
            if (row.isEmpty()) {
                return Optional.empty();
            }
            Map<String, Object> columns = new LinkedHashMap<>();
            SettlementRecordStore.Record record = row.get();
            columns.put("RoundId", record.roundId());
            columns.put("UserId", record.userId());
            columns.put("RoomId", record.roomId());
            columns.put("RoomTypeId", record.roomTypeId());
            columns.put("Seat", record.seat());
            columns.put("ScoreDelta", record.scoreDelta());
            columns.put("AppliedAtMs", record.appliedAtMs());
            // 假结果集：mapper 读的是列名，所以这里给出与列名一致的值。
            try {
                return Optional.of(mapper.map(FakeResultSet.of(columns)));
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException("假结果集映射失败", e);
            }
        }

        @Override
        public OptionalLong queryLong(String sql, Object... args) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<String> queryString(String sql, Object... args) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int update(String sql, Object... args) {
            updates.add(args);
            if (failWith != null) {
                RuntimeException failure = failWith;
                failWith = null;
                throw failure;
            }
            return 1;
        }

        @Override
        public int[] batch(String sql, List<Object[]> batchArgs) {
            throw new UnsupportedOperationException();
        }
    }

    /** 最小结果集：只按列名返回 Long / String / Integer。 */
    private static final class FakeResultSet implements java.lang.reflect.InvocationHandler {
        private final Map<String, Object> columns;

        FakeResultSet(Map<String, Object> columns) {
            this.columns = columns;
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
            switch (method.getName()) {
                case "getLong":
                    return ((Number) columns.get(args[0])).longValue();
                case "getInt":
                    return ((Number) columns.get(args[0])).intValue();
                case "getString":
                    return (String) columns.get(args[0]);
                case "wasNull":
                    return false;
                default:
                    return null;
            }
        }

        static java.sql.ResultSet of(Map<String, Object> columns) {
            return (java.sql.ResultSet) java.lang.reflect.Proxy.newProxyInstance(
                    JdbcSettlementRecordStoreTest.class.getClassLoader(),
                    new Class<?>[] {java.sql.ResultSet.class}, new FakeResultSet(columns));
        }
    }
}
