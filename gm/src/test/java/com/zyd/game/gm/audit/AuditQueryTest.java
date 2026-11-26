package com.zyd.game.gm.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * 审计查询参数的规范化与边界。
 *
 * <p>这些分支的作用是「让一次点开页面不至于把库读瘫」，所以每条边界都要有用例 ——
 * 它们平时不发声，只在有人把 GM 当导出工具用的时候才起作用。
 */
class AuditQueryTest {

    private static final long DAY = 86_400_000L;

    @Test
    void appliesDefaultsWhenNothingGiven() {
        AuditQuery query = AuditQuery.of(null, null, 0, 0, 0, 0);

        assertEquals(AuditQuery.DEFAULT_LIMIT, query.limit());
        assertEquals(0, query.offset());
        assertNull(query.operator(), "空字符串应归一成「不过滤」");
        assertTrue(query.toMs() - query.fromMs() == AuditQuery.DEFAULT_RANGE_HOURS * 3_600_000L,
                "未给时间范围时用默认窗口，实际跨度 " + (query.toMs() - query.fromMs()));
    }

    @Test
    void clampsLimitToUpperBound() {
        assertEquals(AuditQuery.MAX_LIMIT, AuditQuery.of(null, null, 0, 0, 10_000, 0).limit());
    }

    @Test
    void treatsNegativeOffsetAsZero() {
        assertEquals(0, AuditQuery.of(null, null, 0, 0, 10, -5).offset());
    }

    @Test
    void rejectsTooWideRangeInsteadOfSilentlyTruncating() {
        long to = System.currentTimeMillis();
        long from = to - (AuditQuery.MAX_RANGE_DAYS + 1) * DAY;

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> AuditQuery.of(null, null, from, to, 10, 0));

        // 静默截断的后果是「查了很久还是没看到那条」，而原因不在数据里。
        assertTrue(error.getMessage().contains(String.valueOf(AuditQuery.MAX_RANGE_DAYS)),
                "消息要给出上限天数，实际：" + error.getMessage());
    }

    @Test
    void rejectsReversedTimeRange() {
        long to = System.currentTimeMillis();

        assertThrows(IllegalArgumentException.class,
                () -> AuditQuery.of(null, null, to + 1_000, to, 10, 0));
    }

    @Test
    void keepsExplicitFilters() {
        long to = System.currentTimeMillis();
        AuditQuery query = AuditQuery.of("  ops  ", AuditOutcome.FORBIDDEN, to - 1_000, to, 20, 5);

        assertEquals("ops", query.operator(), "过滤值要去掉两端空白");
        assertEquals(AuditOutcome.FORBIDDEN, query.outcome());
        assertEquals(20, query.limit());
        assertEquals(5, query.offset());
    }

    @Test
    void fetchesOneExtraRowToDetectNextPage() {
        // 多取一行就不必执行 COUNT(*)；在只增不改的表上，全表 COUNT 是最慢的一条 SQL。
        assertEquals(51, AuditQuery.of(null, null, 0, 0, 50, 0).fetchLimit());
    }
}
