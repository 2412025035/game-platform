package com.zyd.game.misc.item.retention;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.item.retention.ItemCommandRetentionStore.Row;
import com.zyd.game.misc.mail.MailTestDatabase;

/**
 * {@link JdbcItemCommandRetentionStore} 的<b>真实库</b>用例：统计口径、扫描顺序、按批删除，
 * 以及「按 id 删除时 SQL 仍会再判一次受理时刻」这条安全边界。
 *
 * <h2>缺省跳过</h2>
 * 没给 {@code -Dplatform.db.properties}（仓库外的连接配置）时用 {@code Assume} 跳过；
 * 用例只碰自己建库里的行，不碰任何已有库。
 */
public class JdbcItemCommandRetentionStoreTest {

    private static final String DB = "platform_test_item_retention";
    private static final long USER = 9001L;
    private static final long OTHER = 9002L;
    private static final long NOW = 1_700_000_000_000L;
    private static final long DAY = ItemCommandRetentionPolicy.DAY_MS;

    /** 受理 30 天以上才删。 */
    private static final long CUTOFF = NOW - 30 * DAY;

    private Jdbc jdbc;
    private JdbcItemCommandRetentionStore store;
    private long seq;

    @Before
    public void setUp() {
        jdbc = MailTestDatabase.open(DB);
        jdbc.update("DELETE FROM user_item_command");
        store = new JdbcItemCommandRetentionStore(jdbc);
    }

    @Test
    public void countsOnlyRowsCreatedBeforeCutoff() {
        insert(USER, CUTOFF - DAY);
        insert(OTHER, CUTOFF - 5 * DAY);
        insert(USER, CUTOFF);
        insert(USER, CUTOFF + 1);
        insert(USER, NOW + DAY);

        assertEquals("截止时刻上的行也算（<=）：3 条", 3, store.countEligible(CUTOFF, null));
        assertEquals(2, store.countEligible(CUTOFF, USER));
    }

    @Test
    public void scanReturnsEligibleInCreatedOrderAndRespectsLimitAndUser() {
        String first = insert(USER, CUTOFF - 3 * DAY);
        String second = insert(OTHER, CUTOFF - 2 * DAY);
        String third = insert(USER, CUTOFF - DAY);
        String live = insert(USER, NOW + DAY);

        List<String> page = store.scanEligible(CUTOFF, null, 2).stream().map(Row::commandId).toList();
        assertEquals("按 CreatedAtMs 升序、最多 2 条", List.of(first, second), page);

        List<String> allEligible = store.scanEligible(CUTOFF, null, 10).stream().map(Row::commandId).toList();
        assertEquals(List.of(first, second, third), allEligible);
        assertTrue("未过保留期的不在候选里：" + allEligible, !allEligible.contains(live));

        List<String> userOnly = store.scanEligible(CUTOFF, USER, 10).stream().map(Row::commandId).toList();
        assertEquals(List.of(first, third), userOnly);
    }

    @Test
    public void deleteBatchRemovesOnlyEligibleRows() {
        insert(USER, CUTOFF - 3 * DAY);
        insert(USER, CUTOFF - 2 * DAY);
        insert(OTHER, CUTOFF - DAY);
        insert(USER, CUTOFF + 1);
        insert(USER, NOW + DAY);

        assertEquals(2, store.deleteEligibleBatch(CUTOFF, null, 2));
        assertEquals(1, store.deleteEligibleBatch(CUTOFF, null, 2));
        assertEquals("没有候选后返回 0", 0, store.deleteEligibleBatch(CUTOFF, null, 2));
        assertEquals("只剩两条不该删的", 2, countRows());
    }

    @Test
    public void deleteByIdsRefusesRowsThatAreNotEligible() {
        String eligible = insert(USER, CUTOFF - DAY);
        String notOldEnough = insert(USER, CUTOFF + 1);

        int removed = store.deleteEligibleByCommandIds(CUTOFF, List.of(eligible, notOldEnough));

        assertEquals("只有满足受理时刻条件的那条被删", 1, removed);
        assertTrue("过保留期的已删", find(eligible).isEmpty());
        assertTrue("未到保留期的一行都不能动", !find(notOldEnough).isEmpty());
        assertEquals("空列表直接返回 0", 0, store.deleteEligibleByCommandIds(CUTOFF, List.of()));
    }

    @Test
    public void schemaScriptDeclaresCreatedIndex() {
        // 库里可能早就有这张表（CREATE TABLE IF NOT EXISTS 不会补索引），
        // 所以先删表再按脚本重建 —— 验的是脚本，不是「库里碰巧有」。
        jdbc.update("DROP TABLE IF EXISTS user_item_command");
        MailTestDatabase.recreateSchema(DB);

        List<Integer> found = jdbc.query(
                "SELECT COUNT(*) AS C FROM information_schema.statistics"
                        + " WHERE table_schema = DATABASE() AND table_name = 'user_item_command'"
                        + " AND index_name = 'Idx_Created'",
                rs -> rs.getInt("C"));
        assertEquals("建表脚本必须声明 Idx_Created（清理按 CreatedAtMs 过滤）", 1,
                found.get(0).intValue());
    }

    // ---------------------------------------------------------------- 夹具

    private String insert(long userId, long createdAtMs) {
        String id = "cmd-" + (++seq);
        jdbc.update("INSERT INTO user_item_command(CommandId, UserId, PayloadDigest, Result, CreatedAtMs)"
                + " VALUES(?, ?, ?, ?, ?)", id, userId, "d".repeat(64), "SUCCESS", createdAtMs);
        return id;
    }

    private List<String> find(String commandId) {
        return jdbc.query("SELECT CommandId FROM user_item_command WHERE CommandId = ?",
                rs -> rs.getString("CommandId"), commandId);
    }

    private int countRows() {
        return jdbc.query("SELECT COUNT(*) AS C FROM user_item_command", rs -> rs.getInt("C")).get(0);
    }
}
