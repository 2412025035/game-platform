package com.zyd.game.gameserver.counter;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.gameserver.db.shard.RecordingShardExecutor;
import com.zyd.game.gameserver.db.shard.ShardRouter;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * {@link DbCounter#createTableIfNotExistsInAllTargets()} 的建表覆盖（纯逻辑）。
 *
 * <h2>为什么值得单独测</h2>
 * 按玩家/区服分片时表存在于每个分片。只建默认分片不会报错 —— 直到运行期某个分片第一次
 * 读写才报「表不存在」，而那时报错点是 SQL，很难联想到是建表漏了分片。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code createTableIfNotExists} 改回只对 {@code defaultTargetId()} 建表 →
 * {@link #createsTableInEveryTarget()} 红（只建了 1 个分片）。
 */
public class DbCounterCreateTableTest {

    private static final String TABLE = "C_TestCounter";

    private RecordingShardExecutor shardA;
    private RecordingShardExecutor shardB;
    private ShardRouter router;

    @Before
    public void setUp() {
        shardA = new RecordingShardExecutor("db_a");
        shardB = new RecordingShardExecutor("db_b");
        Map<String, SqlExecutor> byTarget = new LinkedHashMap<String, SqlExecutor>();
        byTarget.put("db_a." + TABLE, shardA);
        byTarget.put("db_b." + TABLE, shardB);
        router = new ShardRouter() {
            @Override
            public String targetOf(long shardKey) {
                return (shardKey == 1L ? "db_a" : "db_b") + "." + TABLE;
            }

            @Override
            public SqlExecutor databaseFor(String targetId) {
                return byTarget.get(targetId);
            }

            @Override
            public List<String> allTargetIds() {
                return Arrays.asList("db_a." + TABLE, "db_b." + TABLE);
            }
        };
    }

    @Test
    public void createsTableInEveryTarget() {
        DbCounter counter = new DbCounter("test", router, TABLE, "Id");
        counter.createTableIfNotExists();

        assertEquals("A 库建一次", 1, shardA.updates().size());
        assertEquals("B 库建一次（只建默认分片会让 B 在运行期报「表不存在」）",
                1, shardB.updates().size());
        assertTrue("语句必须是幂等建表：" + shardA.updates().get(0).sql(),
                shardA.updates().get(0).sql().contains("CREATE TABLE IF NOT EXISTS"));
    }

    @Test
    public void failedTargetIsReportedWithItsName() {
        Map<String, SqlExecutor> byTarget = new LinkedHashMap<String, SqlExecutor>();
        byTarget.put("db_a." + TABLE, new RecordingShardExecutor("db_a"));
        byTarget.put("db_b." + TABLE, new FailingExecutor());
        ShardRouter failingRouter = new ShardRouter() {
            @Override
            public String targetOf(long shardKey) {
                return "db_a." + TABLE;
            }

            @Override
            public SqlExecutor databaseFor(String targetId) {
                return byTarget.get(targetId);
            }

            @Override
            public List<String> allTargetIds() {
                return new ArrayList<String>(byTarget.keySet());
            }
        };

        DbCounter counter = new DbCounter("test", failingRouter, TABLE, "Id");
        try {
            counter.createTableIfNotExists();
            fail("某个分片建表失败必须抛出，不能静默跳过");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带目标：" + expected.getMessage(),
                    expected.getMessage().contains("db_b." + TABLE));
        }
    }

    /** 建表语句一定失败，用来验证失败上报。 */
    private static final class FailingExecutor implements SqlExecutor {

        @Override
        public <T> List<T> query(String sql, com.zyd.game.jdbc.RowMapper<T> mapper, Object... args) {
            return Collections.emptyList();
        }

        @Override
        public <T> java.util.Optional<T> queryOne(String sql, com.zyd.game.jdbc.RowMapper<T> mapper,
                Object... args) {
            return java.util.Optional.empty();
        }

        @Override
        public java.util.OptionalLong queryLong(String sql, Object... args) {
            return java.util.OptionalLong.empty();
        }

        @Override
        public java.util.Optional<String> queryString(String sql, Object... args) {
            return java.util.Optional.empty();
        }

        @Override
        public int update(String sql, Object... args) {
            throw new IllegalStateException("模拟建表失败");
        }

        @Override
        public int[] batch(String sql, List<Object[]> batchArgs) {
            throw new IllegalStateException("模拟建表失败");
        }
    }
}
