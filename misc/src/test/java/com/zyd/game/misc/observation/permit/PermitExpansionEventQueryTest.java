package com.zyd.game.misc.observation.permit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * <b>扩容记录查询的边界</b>：这些参数直接进 SQL 的 {@code LIMIT / OFFSET / WHERE}，
 * 所以每条都要有用例，而不是「控制器看着差不多就通过」。
 *
 * <h2>为什么边界必须写在这里而不是控制器里</h2>
 * GM 与排障脚本可能都查这张表。边界写在共享的 {@code of(...)} 里，两边就自动一致；
 * 写在控制器里，下一个调用方（脚本 / 将来的看板）会漏掉全部边界，
 * 而漏掉的表现是「某次查询把库拖住」，不是报错。
 */
public class PermitExpansionEventQueryTest {

    @Test
    public void defaultsToLastTwentyFourHours() {
        long now = System.currentTimeMillis();
        PermitExpansionEventQuery query = PermitExpansionEventQuery.of(null, 0L, 0L, 0, 0);
        assertEquals("默认每页 50 行", PermitExpansionEventQuery.DEFAULT_LIMIT, query.limit());
        assertEquals(0, query.offset());
        assertNull("空白模块名按不过滤处理", query.module());
        assertTrue("结束时刻默认是现在", query.toMs() <= System.currentTimeMillis() + 1_000L);
        assertEquals("默认窗口 24 小时",
                PermitExpansionEventQuery.DEFAULT_RANGE_HOURS * 3_600_000L, query.toMs() - query.fromMs());
        assertTrue("结束时刻不能早于传入时刻", query.toMs() >= now);
    }

    @Test
    public void clampsLimitAndOffset() {
        PermitExpansionEventQuery query = PermitExpansionEventQuery.of(" sworn_team ", 1_000L, 2_000L, 10_000, -5);
        assertEquals("超过上限必须夹到 MAX_LIMIT", PermitExpansionEventQuery.MAX_LIMIT, query.limit());
        assertEquals("负数 offset 按 0", 0, query.offset());
        assertEquals("模块名去空白后保留", "sworn_team", query.module());
        assertEquals("多取一行用于判下一页", PermitExpansionEventQuery.MAX_LIMIT + 1, query.fetchLimit());
    }

    @Test
    public void rejectsReversedRange() {
        try {
            PermitExpansionEventQuery.of(null, 2_000L, 1_000L, 10, 0);
            fail("结束早于开始必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("fromMs"));
        }
    }

    @Test
    public void rejectsTooWideRangeInsteadOfSilentlyTruncating() {
        long now = System.currentTimeMillis();
        long tooWide = (PermitExpansionEventQuery.MAX_RANGE_DAYS + 1) * 86_400_000L;
        try {
            PermitExpansionEventQuery.of(null, now - tooWide, now, 10, 0);
            fail("超长跨度必须拒绝：静默截断会让「查不到」被误读成「记录没写」");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("跨度"));
        }
    }
}
