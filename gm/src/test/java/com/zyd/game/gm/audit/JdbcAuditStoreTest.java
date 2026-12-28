package com.zyd.game.gm.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.zyd.game.gm.GmTestDatabase;
import com.zyd.game.jdbc.Jdbc;

/**
 * 审计表的真实写入（连 MySQL / MariaDB）。
 *
 * <p><b>为什么这条必须连真库</b>：SQL 的列序、参数类型、以及「VARCHAR 超长会不会被拒」
 * 只有数据库能回答。用假库（H2 之类）测到这里会得到一个偏乐观的结论 ——
 * 生产上跑的是 MySQL 5.7，字符集与严格模式都不一样。
 *
 * <p><b>开启方式</b>：统一走 {@link GmTestDatabase}（显式属性或 {@code -Preal-db-tests}）。
 * 缺省时整类跳过。
 *
 * <p><b>隔离与不清理</b>：写入固定在独立测试库 {@code platform_test_gm_audit}（自动按
 * {@code 13-platform_gm.schema.sql} 建表），不触碰 {@code platform_gm}；审计表「只增不改」，
 * 用例仍不删除自己写的行（不示范应用层删除入口），该库可整体丢弃。
 */
class JdbcAuditStoreTest {

    private static Jdbc jdbc;
    private static JdbcAuditStore store;

    @BeforeAll
    static void openDatabase() {
        jdbc = GmTestDatabase.open("platform_test_gm_audit");
        store = new JdbcAuditStore(jdbc);
    }

    @Test
    void writesAccessAndDenialRows() {
        long now = System.currentTimeMillis();
        String marker = "junit-" + now;

        store.append(new AuditEntry(now, marker, "GET", "/api/gm/info", 200,
                AuditOutcome.OK, 12, "127.0.0.1", "junit", null));
        store.append(new AuditEntry(now + 1, AuditEntry.ANONYMOUS, "GET", "/api/gm/info", 401,
                AuditOutcome.UNAUTHENTICATED, 3, "127.0.0.1", "junit", null));

        long rows = jdbc.queryLong("SELECT COUNT(*) FROM gm_audit_log WHERE Operator = ? OR Operator = ?",
                        marker, AuditEntry.ANONYMOUS)
                .orElse(0L);
        // 匿名行会与历史数据混在一起，所以只断言「至少两条新增」而不是精确值。
        assertTrue(rows >= 2, "至少应写入两行（成功 + 拒绝），实际按 Operator 统计到 " + rows);
    }

    @Test
    void storesOverlongDetailAfterTruncation() {        // 构造期已截断到列宽；这里验的是「截断后的值真的能写进去」，
        // 也就是 detail 列宽与 AuditEntry.MAX_DETAIL 是否对齐。
        long now = System.currentTimeMillis();
        String marker = "junit-long-" + now;

        store.append(new AuditEntry(now, marker, "GET", "/api/gm/big", 500,
                AuditOutcome.SERVER_ERROR, 5, "127.0.0.1", "u".repeat(400), "d".repeat(2000)));

        String stored = jdbc.queryString("SELECT Detail FROM gm_audit_log WHERE Operator = ?", marker)
                .orElse(null);
        assertEquals(AuditEntry.MAX_DETAIL, stored == null ? -1 : stored.length(),
                "落库的 detail 长度应等于列宽上限（截断生效）");
    }

    @Test
    void findsRowsByOperatorNewestFirst() {
        long base = System.currentTimeMillis();
        String marker = "junit-find-" + base;
        store.append(new AuditEntry(base, marker, "GET", "/api/a", 200, AuditOutcome.OK, 1, "1.1.1.1", "junit", null));
        store.append(new AuditEntry(base + 1, marker, "GET", "/api/b", 403, AuditOutcome.FORBIDDEN, 2, "1.1.1.1", "junit", null));
        store.append(new AuditEntry(base + 2, marker, "GET", "/api/c", 401, AuditOutcome.UNAUTHENTICATED, 3, "1.1.1.1", "junit", null));

        AuditQuery pageOne = AuditQuery.of(marker, null, base - 1_000, base + 10_000, 2, 0);
        List<AuditEntry> first = store.find(pageOne);

        assertEquals(2, first.size(), "limit=2 时只能返回两行（多取的那一行要在存储层截掉）");
        assertEquals("/api/c", first.get(0).path(), "必须按 Id 倒序：新的在前");
        assertEquals("/api/b", first.get(1).path());

        AuditQuery pageTwo = AuditQuery.of(marker, null, base - 1_000, base + 10_000, 2, 2);
        List<AuditEntry> second = store.find(pageTwo);
        assertEquals(1, second.size());
        assertEquals("/api/a", second.get(0).path(), "翻到第二页应拿到最旧的那条");
    }

    @Test
    void filtersByOutcome() {
        long base = System.currentTimeMillis();
        String marker = "junit-outcome-" + base;
        store.append(new AuditEntry(base, marker, "GET", "/api/a", 200, AuditOutcome.OK, 1, "1.1.1.1", "junit", null));
        store.append(new AuditEntry(base + 1, marker, "GET", "/api/b", 403, AuditOutcome.FORBIDDEN, 1, "1.1.1.1", "junit", null));

        List<AuditEntry> forbidden = store.find(
                AuditQuery.of(marker, AuditOutcome.FORBIDDEN, base - 1_000, base + 10_000, 10, 0));

        assertEquals(1, forbidden.size());
        assertEquals(AuditOutcome.FORBIDDEN, forbidden.get(0).outcome());
    }

}
