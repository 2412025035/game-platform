package com.zyd.game.gm.actorpermit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.zyd.game.misc.observation.permit.PermitExpansionEvent;
import com.zyd.game.misc.observation.permit.PermitExpansionEventQuery;
import com.zyd.game.misc.observation.permit.PermitExpansionEventQueryStore;

import com.zyd.game.gm.actorpermit.GmActorPermitConfig.ExpansionPage;

/**
 * 扩容查询接口的参数处理与分页语义。
 *
 * <p><b>用假存储而不是起进程</b>：这里要验的是「参数怎么被解释、越界怎么回、字段怎么映射」，
 * 与数据库无关。读侧只有「按时间倒序取一页」，复杂度不足以再养一个真库用例；
 * 建表是否正确由 {@code db/schema} 的脚本与部署期核对保证。
 */
class GmActorPermitControllerTest {

    private final FakeStore store = new FakeStore();

    @Test
    void mapsRowsAndFlagsNextPage() {
        store.rows = List.of(
                event(1_700_000_000_000L, "sworn_team", 64, 96, 812L),
                event(1_700_000_060_000L, "sworn_team", 96, 144, 300L));
        store.hasMore = true;

        ExpansionPage page = controller().list(null, null, null, 2, 0);

        assertEquals(2, page.rows().size());
        assertEquals("sworn_team", page.rows().get(0).module());
        assertEquals(64, page.rows().get(0).fromPermit());
        assertEquals(96, page.rows().get(0).toPermit());
        assertEquals(812L, page.rows().get(0).deniedInWindow());
        assertEquals("node-1", page.rows().get(0).nodeId(), "NodeId 必须透传（GM 要按节点看是哪台扩的）");
        assertTrue(page.hasMore(), "存储说还有下一页");
        assertEquals(2, page.limit());
        assertEquals(0, page.offset());
    }

    @Test
    void reportsNoNextPageWhenStoreSaysSo() {
        store.rows = List.of(event(1_700_000_000_000L, "sworn_user", 64, 96, 5L));
        store.hasMore = false;

        ExpansionPage page = controller().list(null, null, null, 10, 0);

        assertEquals(1, page.rows().size());
        assertFalse(page.hasMore());
    }

    @Test
    void appliesDefaultWindowAndLimit() {
        controller().list(null, null, null, 0, 0);

        PermitExpansionEventQuery seen = store.lastQuery;
        assertEquals(PermitExpansionEventQuery.DEFAULT_LIMIT, seen.limit());
        assertEquals(0, seen.offset());
        assertNull(seen.module(), "没给模块名就不过滤");
        assertEquals(PermitExpansionEventQuery.DEFAULT_RANGE_HOURS * 3_600_000L, seen.toMs() - seen.fromMs(),
                "默认窗口 24 小时");
    }

    @Test
    void passesModuleFilterThrough() {
        controller().list(" sworn_global ", null, null, 5, 10);

        assertEquals("sworn_global", store.lastQuery.module());
        assertEquals(10, store.lastQuery.offset());
    }

    @Test
    void rejectsReversedRangeWith400() {
        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> controller().list(null, 2_000L, 1_000L, 10, 0));
        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode(), "输入问题回 400，不能混成 500");
    }

    @Test
    void rejectsTooWideRangeWith400() {
        long now = System.currentTimeMillis();
        long tooWide = (PermitExpansionEventQuery.MAX_RANGE_DAYS + 1) * 86_400_000L;
        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> controller().list(null, now - tooWide, now, 10, 0));
        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        assertTrue(error.getReason().contains("跨度"), "报错要说清是跨度问题：" + error.getReason());
    }

    private GmActorPermitController controller() {
        return new GmActorPermitController(store);
    }

    private static PermitExpansionEvent event(long occurredAtMs, String module, int from, int to, long denied) {
        return new PermitExpansionEvent(occurredAtMs, "node-1", module, "SWORN", from, to, denied, 512);
    }

    /** 记录最后一次查询并按预设返回；分页与否完全由用例摆布，避免依赖 SQL。 */
    private static final class FakeStore implements PermitExpansionEventQueryStore {

        private List<PermitExpansionEvent> rows = new ArrayList<>();

        private boolean hasMore;

        private PermitExpansionEventQuery lastQuery;

        @Override
        public List<PermitExpansionEvent> find(PermitExpansionEventQuery query) {
            lastQuery = query;
            return rows;
        }

        @Override
        public boolean hasMore(PermitExpansionEventQuery query) {
            return hasMore;
        }
    }
}
