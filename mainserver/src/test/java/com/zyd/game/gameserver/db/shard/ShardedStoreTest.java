package com.zyd.game.gameserver.db.shard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.gameserver.zone.config.UserDbRouteTable;
import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;
import com.zyd.game.jdbc.RowMapper;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * {@link ShardedStore} 的缓存单位与目标标记（纯逻辑：记账执行器冒充两个库）。
 *
 * <h2>为什么值得单独测</h2>
 * 这里有两个都不会抛异常的错法：
 * <ul>
 *   <li>按用户缓存：功能正常，但 map 随玩家数增长（线上表现为内存缓慢上涨）；</li>
 *   <li>丢掉目标标记：SQL 照常执行，但日志里看不出落到了哪个库（排障时只能猜）。</li>
 * </ul>
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link ShardedStore#forTarget(String)} 改成忽略 targetId、固定返回第一个缓存项 →
 * {@link #differentZonesGetDifferentTargetsAndExecutors()} 红（8 服拿到了 7 服的执行器）。
 */
public class ShardedStoreTest {

    private static final long USER_ZONE7 = ZoneUserIdCodec.encode(7, 1);
    private static final long USER_ZONE8 = ZoneUserIdCodec.encode(8, 1);

    private RecordingShardExecutor zone7;
    private RecordingShardExecutor zone8;
    private ZoneUserShardRouter router;
    private ShardedStore<SqlExecutor> shards;

    @Before
    public void setUp() {
        zone7 = new RecordingShardExecutor("user_z7");
        zone8 = new RecordingShardExecutor("user_z8");
        Map<String, RecordingShardExecutor> executors = new LinkedHashMap<String, RecordingShardExecutor>();
        executors.put("user_z7", zone7);
        executors.put("user_z8", zone8);
        UserDbRouteTable table = routeTable();
        router = new ZoneUserShardRouter(() -> table, executors::get, "user_item");
        shards = new ShardedStore<SqlExecutor>(router, (targetId, executor) -> executor);
    }

    @Test
    public void sameUserReusesTheSameTargetAndExecutor() {
        SqlExecutor first = shards.handleOf(USER_ZONE7).store();
        SqlExecutor second = shards.handleOf(USER_ZONE7).store();

        assertSame("同一个目标必须复用同一个执行器（否则每次调用都新建包装）", first, second);
        assertEquals("缓存条目数是目标数，不是用户数", 1, shards.cachedTargetCount());
        assertEquals("目标标识要能直接回答这条 SQL 去了哪", "user_z7.user_item", shards.targetOf(USER_ZONE7));
    }

    @Test
    public void differentZonesGetDifferentTargetsAndExecutors() {
        SqlExecutor shard7 = shards.handleOf(USER_ZONE7).store();
        SqlExecutor shard8 = shards.handleOf(USER_ZONE8).store();

        assertNotSame("不同区不能共用执行器", shard7, shard8);
        assertEquals(2, shards.cachedTargetCount());
        assertTrue("7 服的目标里要有 user_z7：" + shard7,
                shard7.toString().contains("target=user_z7.user_item"));
        assertTrue("8 服的目标里要有 user_z8：" + shard8,
                shard8.toString().contains("target=user_z8.user_item"));
    }

    @Test
    public void handleExposesTheTargetForErrorMessages() {
        ShardHandle<SqlExecutor> handle = shards.handleOf(USER_ZONE8);

        assertEquals("user_z8.user_item", handle.targetId());
        assertSame("handle 里的仓储与 handleOf() 是同一个", shards.handleOf(USER_ZONE8).store(), handle.store());
    }

    @Test
    public void databaseOfIsTheSameAsTargetThenDatabase() {
        assertSame("databaseOf 只是两步的组合，不能另建一个池/执行器",
                zone7, router.databaseOf(USER_ZONE7));
        assertSame(zone8, router.databaseOf(USER_ZONE8));
    }

    @Test
    public void failedSqlKeepsTheOriginalException() {
        IllegalStateException boom = new IllegalStateException("底层连接失败");
        SqlExecutor failing = new FailingExecutor(boom);
        UserShardRouter failingRouter = new FunctionUserShardRouter(
                userId -> "shard0.user_item", targetId -> failing);
        ShardedStore<SqlExecutor> failingShards =
                new ShardedStore<SqlExecutor>(failingRouter, (targetId, executor) -> executor);

        try {
            failingShards.handleOf(1L).store().update("UPDATE t SET a = 1");
            fail("底层失败必须上抛");
        } catch (IllegalStateException e) {
            assertSame("不能换成新异常：调用方按类型分支（例如 SQLState 23000 判重复写入）", boom, e);
        }
    }

    /** 六种能力都抛同一个异常，用来验证「只记日志、不改类型」。 */
    private static final class FailingExecutor implements SqlExecutor {

        private final RuntimeException error;

        private FailingExecutor(RuntimeException error) {
            this.error = error;
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            throw error;
        }

        @Override
        public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... args) {
            throw error;
        }

        @Override
        public OptionalLong queryLong(String sql, Object... args) {
            throw error;
        }

        @Override
        public Optional<String> queryString(String sql, Object... args) {
            throw error;
        }

        @Override
        public int update(String sql, Object... args) {
            throw error;
        }

        @Override
        public int[] batch(String sql, List<Object[]> batchArgs) {
            throw error;
        }
    }

    private static UserDbRouteTable routeTable() {
        Set<Integer> all = new LinkedHashSet<Integer>(Arrays.asList(7, 8));
        Map<Integer, Set<Integer>> units = new LinkedHashMap<Integer, Set<Integer>>();
        units.put(70, all);
        return UserDbRouteTable.of(Collections.<Integer, String>emptyMap(), all, units);
    }
}
