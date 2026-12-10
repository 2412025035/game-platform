package com.zyd.game.misc.observation.permit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.jdbc.Jdbc;

/**
 * <b>扩容记录的真库端到端</b>：建表脚本 → 批量 INSERT → 分页查询（含模块过滤 / 下一页判定）。
 *
 * <h2>为什么必须有这一条（而不能只靠假 store）</h2>
 * 假 store 只能证明「入队/重试/丢弃/关闭」这套编排对，**证明不了 SQL 与表结构对**：
 * 列顺序写反、列数不匹配、`BIGINT` 与 `int` 的往返、`TINYINT` 默认值、`utf8mb4` 下的中文模块名 ——
 * 这些错误在假 store 上全绿，在真库上第一条 INSERT 就炸。
 *
 * <h2>怎么跑</h2>
 * 缺省跳过（{@code misc} 不声明 MySQL 驱动）。带真库跑：
 * <pre>{@code
 * mvn -o -Preal-db-tests -f misc/pom.xml test -Dplatform.db.properties=<仓库外的 properties>
 * }</pre>
 * 它会自建夹具库 {@code platform_test_permit} 并执行 {@code db/schema/13-platform_gm.schema.sql}；
 * <b>不会</b>碰生产库 {@code platform_gm}。
 *
 * <h2>隔离方式</h2>
 * 每个用例 {@code @Before} 清表（{@code DELETE FROM actor_permit_expansion_log}）。
 * 不换库名、不随机库：夹具库固定，清表比建库快，而且「上一轮残留」不会变成假绿
 * （断言都比对具体的行集合，残留会立刻让条数不符）。
 */
public class JdbcPermitExpansionEventStoreDbTest {

    private Jdbc jdbc;

    private JdbcPermitExpansionEventStore store;

    private JdbcPermitExpansionEventQueryStore query;

    @Before
    public void setUp() {
        jdbc = PermitExpansionTestDatabase.open();
        jdbc.update("DELETE FROM actor_permit_expansion_log");
        store = new JdbcPermitExpansionEventStore(jdbc);
        query = new JdbcPermitExpansionEventQueryStore(jdbc);
    }

    @After
    public void tearDown() {
        if (jdbc != null) {
            jdbc.update("DELETE FROM actor_permit_expansion_log");
        }
    }

    /** 列顺序 / 类型往返：八个字段逐个回读，一个都不能错位。 */
    @Test
    public void insertBatchRoundTripsEveryColumn() {
        PermitExpansionEvent event = new PermitExpansionEvent(
                1_700_000_000_123L, "zone-1", "sworn_team", "SWORN", 64, 96, 812L, 512);
        store.insertBatch(List.of(event));

        List<PermitExpansionEvent> rows = query.find(
                PermitExpansionEventQuery.of(null, 1_700_000_000_000L, 1_700_000_999_999L, 10, 0));

        assertEquals(1, rows.size());
        assertEquals("毫秒时间戳必须原样往返（BIGINT）", event, rows.get(0));
        assertEquals("NodeId", "zone-1", rows.get(0).nodeId());
        assertEquals("中文模块名在 utf8mb4 下必须能往返",
                "结义_队伍", insertAndReadBack("结义_队伍").module());
    }

    /** 分页：按 OccurredAtMs 倒序，offset 生效，hasMore 在最后一页为 false。 */
    @Test
    public void pagesAreOrderedDescendingAndHasMoreIsAccurate() {
        store.insertBatch(events(1, 5));
        long from = 1_700_000_000_000L;
        long to = 1_700_009_999_999L;

        List<PermitExpansionEvent> first = query.find(
                PermitExpansionEventQuery.of(null, from, to, 2, 0));
        assertEquals("第 1 页 2 行", 2, first.size());
        assertEquals("最新的在前", 5L, first.get(0).deniedInWindow());
        assertEquals(4L, first.get(1).deniedInWindow());
        assertTrue("后面还有行", query.hasMore(PermitExpansionEventQuery.of(null, from, to, 2, 0)));

        List<PermitExpansionEvent> last = query.find(
                PermitExpansionEventQuery.of(null, from, to, 2, 4));
        assertEquals("第 3 页只剩 1 行", 1, last.size());
        assertEquals(1L, last.get(0).deniedInWindow());
        assertFalse("最后一页不该说还有下一页",
                query.hasMore(PermitExpansionEventQuery.of(null, from, to, 2, 4)));
        assertTrue("取完不该多返回（多取的那行必须被切掉）",
                query.find(PermitExpansionEventQuery.of(null, from, to, 2, 2)).size() == 2);
    }

    /** 模块过滤：两个模块交错写入，过滤后只留目标模块，且仍按时间倒序。 */
    @Test
    public void moduleFilterNarrowsTheResult() {
        List<PermitExpansionEvent> batch = new ArrayList<>();
        batch.add(event(1, "sworn_team"));
        batch.add(event(2, "sworn_user"));
        batch.add(event(3, "sworn_team"));
        store.insertBatch(batch);

        List<PermitExpansionEvent> team = query.find(
                PermitExpansionEventQuery.of("sworn_team", 1_700_000_000_000L, 1_700_009_999_999L, 10, 0));
        assertEquals(2, team.size());
        assertEquals(3L, team.get(0).deniedInWindow());
        assertEquals(1L, team.get(1).deniedInWindow());
        assertTrue("过滤后只有 2 行，不该说还有下一页",
                !query.hasMore(PermitExpansionEventQuery.of("sworn_team", 1_700_000_000_000L,
                        1_700_009_999_999L, 10, 0)));
    }

    /** 空批不借连接、不报错（writer 在关闭路径上会以空批进到这里）。 */
    @Test
    public void emptyBatchIsANoOp() {
        store.insertBatch(List.of());
        assertEquals(0, countRows());
    }

    /**
     * <b>真正的端到端</b>：writer 入队 → 后台线程批量 INSERT → 关闭时写完 → 真库可查。
     * 这条把「异步编排 + SQL + 表结构」串起来，是之前假 store 用例盖不到的那一段。
     */
    @Test
    public void writerFlushesEverythingToTheRealTable() {
        PermitExpansionEventWriter writer = PermitExpansionEventWriter.create(store, message -> { });
        try {
            for (int i = 1; i <= 25; i++) {
                writer.append(event(i, i % 2 == 0 ? "sworn_team" : "sworn_user"));
            }
        } finally {
            writer.close();
        }

        assertEquals("关闭后必须全部落库（一条都不能少）", 25, countRows());
        assertEquals("writer 的计数必须与库里的行数一致", 25L, writer.written());
        assertEquals(0L, writer.dropped());

        List<PermitExpansionEvent> team = query.find(PermitExpansionEventQuery.of(
                "sworn_team", 1_700_000_000_000L, 1_700_009_999_999L, 200, 0));
        assertEquals("偶数序号是 sworn_team", 12, team.size());
    }

    private PermitExpansionEvent insertAndReadBack(String module) {
        store.insertBatch(List.of(new PermitExpansionEvent(
                1_700_000_500_000L, "", module, "GLOBAL", 8, 12, 1L, 16)));
        List<PermitExpansionEvent> rows = query.find(PermitExpansionEventQuery.of(
                module, 1_700_000_000_000L, 1_700_009_999_999L, 1, 0));
        if (rows.isEmpty()) {
            throw new AssertionError("刚写入的模块名读不回来：" + module);
        }
        return rows.get(0);
    }

    private int countRows() {
        return (int) jdbc.queryLong("SELECT COUNT(*) FROM actor_permit_expansion_log").orElse(-1L);
    }

    private static List<PermitExpansionEvent> events(int from, int to) {
        List<PermitExpansionEvent> list = new ArrayList<>();
        for (int i = from; i <= to; i++) {
            list.add(event(i, "sworn_team"));
        }
        return list;
    }

    /** 时间戳按序号单调递增，`deniedInWindow` 直接取序号，便于断言顺序。 */
    private static PermitExpansionEvent event(int seq, String module) {
        return new PermitExpansionEvent(1_700_000_000_000L + seq, "zone-1", module, "SWORN",
                64 * seq, 96 * seq, seq, 512);
    }
}
