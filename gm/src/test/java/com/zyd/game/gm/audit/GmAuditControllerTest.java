package com.zyd.game.gm.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

/**
 * 审计查询接口的参数处理与分页语义。
 *
 * <p>用假存储而不是起进程：这里要验的是「参数怎么被解释、越界怎么回」，
 * 与数据库无关。真库的 SQL 行为在 {@code JdbcAuditStoreTest} 里验。
 */
class GmAuditControllerTest {

    private final FakeStore store = new FakeStore();

    @Test
    void returnsRowsAndFlagsNextPage() {
        // 存储按 limit 返回；取满一页时 hasMore=true（语义是「可能还有」，见 AuditPage）。
        store.rows = List.of(entry("ops", AuditOutcome.OK), entry("-", AuditOutcome.UNAUTHENTICATED));

        AuditPage page = controller().list(null, null, null, null, 2, 0);

        assertEquals(2, page.rows().size());
        assertTrue(page.hasMore(), "取满一页时应提示可能还有下一页");
        assertEquals(2, page.limit());
    }

    @Test
    void reportsNoNextPageWhenPageIsNotFull() {
        store.rows = List.of(entry("ops", AuditOutcome.OK));

        AuditPage page = controller().list(null, null, null, null, 10, 0);

        assertFalse(page.hasMore(), "没取满一页就说明到底了");
    }

    @Test
    void appliesDefaultWindowAndLimit() {
        controller().list(null, null, null, null, 0, 0);

        AuditQuery seen = store.lastQuery;
        assertEquals(AuditQuery.DEFAULT_LIMIT, seen.limit());
        assertNull(seen.operator());
        assertNull(seen.outcome());
    }

    @Test
    void parsesOutcomeCaseInsensitively() {
        controller().list("ops", "forbidden", null, null, 5, 0);

        assertEquals(AuditOutcome.FORBIDDEN, store.lastQuery.outcome());
        assertEquals("ops", store.lastQuery.operator());
    }

    @Test
    void rejectsUnknownOutcomeWith400() {
        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> controller().list(null, "not-a-real-outcome", null, null, 5, 0));

        assertEquals(400, error.getStatusCode().value(), "输入问题回 400，不是 500");
        assertTrue(String.valueOf(error.getReason()).contains("OK"),
                "错误消息要列出可选值，实际：" + error.getReason());
    }

    @Test
    void rejectsTooWideRangeWith400() {
        long to = System.currentTimeMillis();
        long from = to - (AuditQuery.MAX_RANGE_DAYS + 1) * 86_400_000L;

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> controller().list(null, null, from, to, 5, 0));

        assertEquals(400, error.getStatusCode().value());
    }

    private GmAuditController controller() {
        return new GmAuditController(store);
    }

    private static AuditEntry entry(String operator, AuditOutcome outcome) {
        return new AuditEntry(System.currentTimeMillis(), operator, "GET", "/api/gm/info", 200,
                outcome, 1, "127.0.0.1", "junit", null);
    }

    private static final class FakeStore implements AuditQueryStore {
        private List<AuditEntry> rows = List.of();
        private AuditQuery lastQuery;

        @Override
        public List<AuditEntry> find(AuditQuery query) {
            lastQuery = query;
            List<AuditEntry> result = new ArrayList<>();
            for (AuditEntry entry : rows) {
                if (result.size() >= query.limit()) {
                    break;
                }
                result.add(entry);
            }
            return result;
        }
    }
}
