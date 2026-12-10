package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.gameserver.db.shard.SingleUserShardRouter;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.storage.PlatformWriteModes;
import com.zyd.game.misc.storage.append.AppendOnlyJournal;

/**
 * {@link JournalItemAuditStore} 的真实库用例：<b>只追加流水、入队后批量写、重复记录幂等</b>。
 *
 * <h2>与旧实现的一处语义变化</h2>
 * 旧实现把「唯一键冲突」当异常抛出（诊断「并发重复」）。迁移后冲突可能来自回放，
 * 两者在 SQL 层不可区分，所以写入是幂等的：同一行写两次仍然只有一行。
 * 正确性的保证是「同一用户只有一个写者」，不是那条诊断。
 */
public class JournalItemAuditStoreTest {

    private static final String FIXTURE_DATABASE = "platform_test_item";

    private static Jdbc jdbc;

    private AppendOnlyJournal<LedgerRow> journal;

    private JournalItemAuditStore store;

    @BeforeClass
    public static void openDatabase() {
        jdbc = ItemStoreTestDatabase.open(FIXTURE_DATABASE);
    }

    @Before
    public void setUp() {
        jdbc.update("DELETE FROM user_item_ledger");
        PlatformWriteModes.ensureRegistered();
        journal = new AppendOnlyJournal<>("user_item_ledger",
                new LedgerJournalSink(new SingleUserShardRouter(jdbc, "item.user_item_ledger")),
                LedgerRow.CODEC, 100, 10, null);
        store = new JournalItemAuditStore(journal);
    }

    @Test
    public void record写入流水行() {
        store.record(command("c1", 1L, "GM_GRANT",
                delta(ItemType.CURRENCY, 1, 10), delta(ItemType.CURRENCY, 2, 5)));
        assertEquals("入队不写库（写库由刷库节拍驱动）", 0L, countRows());

        journal.flush();
        assertEquals(2L, countRows());
        assertEquals("GM_GRANT", jdbc.queryString(
                "SELECT Reason FROM user_item_ledger WHERE CommandId = ? LIMIT 1", "c1").orElseThrow());
    }

    @Test
    public void recordAll批量入队() {
        store.recordAll(List.of(
                command("c1", 1L, "GM_GRANT", delta(ItemType.CURRENCY, 1, 10)),
                command("c2", 1L, "CONSUME", delta(ItemType.CURRENCY, 1, -4))));

        journal.flush();
        assertEquals(2L, countRows());
    }

    @Test
    public void 重复record是幂等的() {
        store.record(command("c1", 1L, "GM_GRANT", delta(ItemType.CURRENCY, 1, 10)));
        journal.flush();
        // 回放/重试：同一行再写一次，唯一键把它变成空操作。
        store.record(command("c1", 1L, "GM_GRANT", delta(ItemType.CURRENCY, 1, 10)));
        journal.flush();

        assertEquals("同一事实只能有一条（回放安全）", 1L, countRows());
    }

    @Test
    public void 负数增量可以记录() {
        store.record(command("c1", 1L, "BUG_RECLAIM", delta(ItemType.CURRENCY, 1, -30)));
        journal.flush();

        assertEquals(-30L, jdbc.queryLong(
                "SELECT Delta FROM user_item_ledger WHERE CommandId = ?", "c1").orElseThrow());
    }

    @Test
    public void 类型之间不串() {
        store.record(command("c1", 1L, "GM_GRANT",
                delta(ItemType.CURRENCY, 1, 10), delta(ItemType.PROP, 1, 7)));
        journal.flush();

        assertEquals(2L, countRows());
    }

    @Test
    public void 空命令与零增量在构造期被拒绝() {
        try {
            new ItemCommand("c1", 1L, "GM_GRANT", List.of());
            fail("应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("至少一个增量"));
        }
        try {
            delta(ItemType.CURRENCY, 1, 0);
            fail("应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("不能为 0"));
        }
    }

    @Test
    public void 同一条命令里同一物品出现两次在构造期被拒绝() {
        try {
            command("c1", 1L, "GM_GRANT",
                    delta(ItemType.CURRENCY, 1, 1), delta(ItemType.CURRENCY, 1, 2));
            fail("应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("出现了两次"));
        }
    }

    private static long countRows() {
        return jdbc.queryLong("SELECT COUNT(*) FROM user_item_ledger").orElse(0L);
    }

    private static ItemCommand.Delta delta(ItemType type, int defineId, long amount) {
        return new ItemCommand.Delta(type, defineId, amount);
    }

    private static ItemCommand command(String commandId, long userId, String reason,
                                       ItemCommand.Delta... deltas) {
        return new ItemCommand(commandId, userId, reason, List.of(deltas));
    }
}
