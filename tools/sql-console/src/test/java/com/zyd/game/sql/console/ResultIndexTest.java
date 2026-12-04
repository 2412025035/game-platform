package com.zyd.game.sql.console;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** {@link ResultIndex} 的记录、淘汰与过期语义。 */
public class ResultIndexTest {

    private static StatementResult query(String sql) {
        return new StatementResult(0, sql, 1, List.of("v"), List.of(List.of("1")), -1, false, null);
    }

    @Test
    public void recordsStatementAndFindsIt() {
        ResultIndex index = new ResultIndex();
        index.put("r1", "p1", List.of(query("select 1")));

        ResultIndex.StatementInfo info = index.get("r1", 0);
        assertEquals("p1", info.profileId());
        assertEquals("select 1", info.sql());
        assertTrue(info.query());
    }

    @Test
    public void updateIsMarkedNotQuery() {
        ResultIndex index = new ResultIndex();
        index.put("r1", "p1",
                List.of(new StatementResult(0, "update t", 1, null, null, 3, false, null)));
        assertFalse(index.get("r1", 0).query());
    }

    @Test
    public void evictsOldestBeyondLimit() {
        ResultIndex index = new ResultIndex();
        for (int i = 1; i <= ResultIndex.MAX_RESULTS + 5; i++) {
            index.put("r" + i, "p1", List.of(query("select " + i)));
        }
        assertEquals(ResultIndex.MAX_RESULTS, index.size());
        try {
            index.get("r1", 0);
            fail("最旧的执行信息应当已被淘汰");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("过期"));
        }
        assertEquals("select " + (ResultIndex.MAX_RESULTS + 5),
                index.get("r" + (ResultIndex.MAX_RESULTS + 5), 0).sql());
    }

    @Test
    public void unknownResultIdFails() {
        try {
            new ResultIndex().get("r999", 0);
            fail("未知编号应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("过期"));
        }
    }

    @Test
    public void indexOutOfRangeFails() {
        ResultIndex index = new ResultIndex();
        index.put("r1", "p1", List.of(query("select 1")));
        try {
            index.get("r1", 1);
            fail("越界序号应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("没有第 1 个结果"));
        }
    }
}
