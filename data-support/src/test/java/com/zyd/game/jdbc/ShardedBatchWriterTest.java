package com.zyd.game.jdbc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.Test;

/**
 * {@link ShardedBatchWriter} 的语义：<b>一个目标一条语句 / 失败精确到目标</b>。
 *
 * <h2>为什么要这组用例</h2>
 * 它守的是「分库分表之后批量还对不对」：同目标的行必须合成一条语句（否则往返次数等于用户数），
 * 跨目标绝不能合成一条（那是不同连接），而失败时必须说清「哪些目标已经写完」——
 * 否则调用方会把已完成的也回滚，余额被加两次。
 *
 * <p>用假的 {@link Jdbc}（真实连接不可用时也能验聚合与失败语义；SQL 形状由
 * {@link DeferredSqlTest} 覆盖）。
 */
public class ShardedBatchWriterTest {

    /** 记录收到的语句，可按目标注入失败。 */
    private static final class Recorder implements ShardedBatchWriter.SqlExecutor {

        private final String id;

        private final List<String> sqls = new ArrayList<>();

        private final List<Object[]> args = new ArrayList<>();

        private boolean fail;

        Recorder(String id) {
            this.id = id;
        }

        @Override
        public int update(String sql, Object... bindArgs) {
            if (fail) {
                throw new IllegalStateException("目标 " + id + " 写失败");
            }
            sqls.add(sql);
            args.add(bindArgs);
            return 1;
        }
    }

    @Test
    public void eachTargetGetsExactlyOneStatement() {
        Recorder shard0 = new Recorder("shard0");
        Recorder shard1 = new Recorder("shard1");
        Map<String, List<Object[]>> rows = ShardedBatchWriter.newTargets();
        rows.put("shard0.user_item", List.<Object[]>of(new Object[] {1L, "currency", 1, 5L},
                new Object[] {2L, "currency", 1, 7L}));
        rows.put("shard1.user_item", List.<Object[]>of(new Object[] {3L, "prop", 2, 9L}));

        ShardedBatchWriter.Result result = ShardedBatchWriter.write(
                target -> target.startsWith("shard0") ? shard0 : shard1,
                "INSERT INTO user_item VALUES ", "(?, ?, ?, ?)", "", rows);

        assertEquals(3, result.rows());
        assertEquals("一个目标一条语句", 2, result.statements());
        assertEquals(1, shard0.sqls.size());
        assertEquals("同目标的两行合成一条", 8, shard0.args.get(0).length);
        assertEquals(1, shard1.sqls.size());
    }

    @Test
    public void emptyTargetIsSkipped() {
        Recorder shard0 = new Recorder("shard0");
        Map<String, List<Object[]>> rows = ShardedBatchWriter.newTargets();
        rows.put("shard0.user_item", List.of());

        ShardedBatchWriter.Result result = ShardedBatchWriter.write(
                target -> shard0, "INSERT INTO t VALUES ", "(?)", "", rows);

        assertEquals(0, result.rows());
        assertEquals("没有行的目标不该发空语句", 0, result.statements());
        assertTrue(shard0.sqls.isEmpty());
    }

    @Test
    public void failureReportsWhichTargetsCompleted() {
        Recorder shard0 = new Recorder("shard0");
        Recorder shard1 = new Recorder("shard1");
        shard1.fail = true;
        Map<String, List<Object[]>> rows = ShardedBatchWriter.newTargets();
        rows.put("shard0.user_item", List.<Object[]>of(new Object[] {1L}));
        rows.put("shard1.user_item", List.<Object[]>of(new Object[] {2L}));

        try {
            ShardedBatchWriter.write(target -> target.startsWith("shard0") ? shard0 : shard1,
                    "INSERT INTO t VALUES ", "(?)", "", rows);
            fail("目标写失败必须抛");
        } catch (ShardedBatchWriter.ShardedBatchException e) {
            assertEquals(List.of("shard0.user_item"), e.completedTargets());
            assertEquals("shard1.user_item", e.failedTarget());
            assertTrue(e.getMessage(), e.getMessage().contains("shard1"));
        }
    }

    @Test
    public void unknownTargetFailsLoudly() {
        Map<String, List<Object[]>> rows = ShardedBatchWriter.newTargets();
        rows.put("shard9.user_item", List.<Object[]>of(new Object[] {1L}));

        try {
            ShardedBatchWriter.write(target -> null, "INSERT INTO t VALUES ", "(?)", "", rows);
            fail("解析不到连接必须当场失败（否则会在执行时才 NPE）");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("shard9.user_item"));
        }
    }
}
