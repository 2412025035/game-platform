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
import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemOverflowPolicy;
import com.zyd.game.misc.item.ItemOverflowRule;
import com.zyd.game.misc.item.ItemRef;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemStorageMode;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.item.SimpleItemCatalog;
import com.zyd.game.misc.storage.PlatformWriteModes;
import com.zyd.game.misc.storage.append.AppendOnlyJournal;

/**
 * {@link JournalItemAuditStore} 的真实库用例：<b>只追加流水、入队后批量写、重复记录幂等</b>。
 *
 * <h2>与旧实现的一处语义变化</h2>
 * 旧实现把「唯一键冲突」当异常抛出（诊断「并发重复」）。迁移后冲突可能来自回放，
 * 两者在 SQL 层不可区分，所以写入是幂等的：同一行写两次仍然只有一行。
 * 正确性的保证是「同一用户只有一个写者」，不是那条诊断。
 *
 * <h2>溢出记录的真库形态（2026-12-11 裁决 4）</h2>
 * 末尾三条用例把「发放 → 溢出 → 流水落库」整条链路跑在真库上：余额与
 * {@code user_item_ledger} 都是真实写入，断言的是库里的 {@code Requested / Granted /
 * Overflow / Policy / Remainder} 五列。缺了它们，{@code clamp} / {@code reject} / {@code convert}
 * 只被假存储验证过 —— 而溢出的价值恰恰在于「能对着库回答玩家为什么只到账这么多」。
 */
public class JournalItemAuditStoreTest {

    private static final String FIXTURE_DATABASE = "platform_test_item";

    /** 溢出记录用例的用户：与其它用例的用户分开，避免互踩库里的余额与命令记录。 */
    private static final long USER = 9001L;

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
        jdbc.update("DELETE FROM user_item WHERE UserId = ?", USER);
        jdbc.update("DELETE FROM user_item_command WHERE UserId = ?", USER);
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
    /**
     * {@code clamp} 的真库形态：截断不是「什么都没发生」，库里必须有一行解释
     * 「应发 3、实发 2、溢出 1」。只断言余额的话，那 1 个东西的去向在数据里没有答案。
     */
    @Test
    public void clampOverflowLeavesOneLedgerRow() {
        ItemWriteTestFixture fixture = freshFixture();
        fixture.itemStore.add(USER, ItemType.PROP, 102, 8L);

        ItemResult result = fixture.service.grant(ItemChangeContext.ofGenerated(USER,
                ItemChangeReason.GM_GRANT, List.of(Item.of(ItemType.PROP, 102, 3))));

        assertEquals(ItemResult.SUCCESS, result);
        fixture.flushAll();

        assertEquals("余额截断到上限", 10L, balanceOf(ItemType.PROP, 102));
        assertEquals("一条命令对一项只有一行", 1L, ledgerCountOf(ItemType.PROP, 102));
        assertEquals("应发（原始意图）", 3L, ledgerLongOf(ItemType.PROP, 102, "Requested"));
        assertEquals("实发", 2L, ledgerLongOf(ItemType.PROP, 102, "Granted"));
        assertEquals("溢出", 1L, ledgerLongOf(ItemType.PROP, 102, "Overflow"));
        assertEquals("clamp", ledgerTextOf(ItemType.PROP, 102, "Policy"));
        assertEquals(0L, ledgerLongOf(ItemType.PROP, 102, "Remainder"));
    }

    /**
     * {@code reject} 的真库形态：整件拒收是终局结论，即使余额一个字节都没变也要有一行
     * （{@code Granted = 0}）。同一命令里另一件照常发放 —— 拒收不连坐整单。
     */
    @Test
    public void rejectOverflowLeavesOneLedgerRow() {
        ItemWriteTestFixture fixture = freshFixture();
        fixture.itemStore.add(USER, ItemType.PROP, 104, 8L);

        ItemResult result = fixture.service.grant(ItemChangeContext.ofGenerated(USER,
                ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 101, 5), Item.of(ItemType.PROP, 104, 3))));

        assertEquals("被拒的那件不影响同一命令里的其它物品", ItemResult.SUCCESS, result);
        fixture.flushAll();

        assertEquals("另一件照常发放", 5L, balanceOf(ItemType.PROP, 101));
        assertEquals("被拒的余额不动", 8L, balanceOf(ItemType.PROP, 104));
        assertEquals("拒收也必须留一行（余额没变不代表没发生）",
                1L, ledgerCountOf(ItemType.PROP, 104));
        assertEquals(3L, ledgerLongOf(ItemType.PROP, 104, "Requested"));
        assertEquals("整件拒收：实发 0", 0L, ledgerLongOf(ItemType.PROP, 104, "Granted"));
        assertEquals(3L, ledgerLongOf(ItemType.PROP, 104, "Overflow"));
        assertEquals("reject", ledgerTextOf(ItemType.PROP, 104, "Policy"));
    }

    /**
     * {@code convert} 的真库形态：溢出按比例折算成目标物品，凑不满一份的余数丢弃但要留痕
     * （{@code Remainder} 那一列就是回答「剩下的 3 去哪了」的地方）。
     */
    @Test
    public void convertOverflowLeavesOneLedgerRowWithRemainder() {
        ItemWriteTestFixture fixture = freshFixture();
        fixture.itemStore.add(USER, ItemType.PROP, 105, 8L);

        ItemResult result = fixture.service.grant(ItemChangeContext.ofGenerated(USER,
                ItemChangeReason.GM_GRANT, List.of(Item.of(ItemType.PROP, 105, 25))));

        assertEquals(ItemResult.SUCCESS, result);
        fixture.flushAll();

        assertEquals("实发补满上限", 10L, balanceOf(ItemType.PROP, 105));
        assertEquals("溢出 23 按 10:1 折算成 2 个货币", 2L, balanceOf(ItemType.CURRENCY, 1));
        assertEquals(1L, ledgerCountOf(ItemType.PROP, 105));
        assertEquals(25L, ledgerLongOf(ItemType.PROP, 105, "Requested"));
        assertEquals(2L, ledgerLongOf(ItemType.PROP, 105, "Granted"));
        assertEquals(23L, ledgerLongOf(ItemType.PROP, 105, "Overflow"));
        assertEquals("convert", ledgerTextOf(ItemType.PROP, 105, "Policy"));
        assertEquals("余数 3 凑不满一份，必须留痕", 3L,
                ledgerLongOf(ItemType.PROP, 105, "Remainder"));
    }

    /**
     * 有审计物品（{@code LEDGER}）时，溢出不能另开一行：唯一键 {@code (CommandId, ItemType,
     * DefineId)} 决定「一条命令对一项只有一行」，应发 / 实发 / 溢出只能写进原来那一行。
     * 同一命令里的形态 R 物品照常发放，但它没声明审计，就不该出现在流水里 ——
     * 「溢出必留记录」不等于「所有物品都记流水」。
     */
    @Test
    public void auditedItemOverflowMergesIntoOneRow() {
        ItemWriteTestFixture fixture = freshFixture();
        fixture.itemStore.add(USER, ItemType.CURRENCY, 2, 8L);

        ItemResult result = fixture.service.grant(ItemChangeContext.of(USER,
                ItemChangeReason.GM_GRANT, "cmd-audited-overflow-1",
                List.of(Item.of(ItemType.CURRENCY, 2, 3), Item.of(ItemType.PROP, 101, 5))));

        assertEquals(ItemResult.SUCCESS, result);
        fixture.flushAll();

        assertEquals("余额截断到上限", 10L, balanceOf(ItemType.CURRENCY, 2));
        assertEquals("另一件形态 R 照常发放", 5L, balanceOf(ItemType.PROP, 101));
        assertEquals("审计物品的溢出与增量合并成同一行", 1L,
                ledgerCountOf(ItemType.CURRENCY, 2));
        assertEquals("形态 R 没声明审计：不该出现在流水里", 0L,
                ledgerCountOf(ItemType.PROP, 101));
        assertEquals(3L, ledgerLongOf(ItemType.CURRENCY, 2, "Requested"));
        assertEquals(2L, ledgerLongOf(ItemType.CURRENCY, 2, "Granted"));
        assertEquals(1L, ledgerLongOf(ItemType.CURRENCY, 2, "Overflow"));
        assertEquals("clamp", ledgerTextOf(ItemType.CURRENCY, 2, "Policy"));
        assertEquals("行里要能追到是哪条命令", "cmd-audited-overflow-1",
                ledgerTextOf(ItemType.CURRENCY, 2, "CommandId"));
        assertEquals("以及为什么变", "GM_GRANT", ledgerTextOf(ItemType.CURRENCY, 2, "Reason"));
    }

    /** 每个溢出用例一套新夹具：余额快照是缓存（删库不清缓存），复用会带上一个用例的余额。 */
    private static ItemWriteTestFixture freshFixture() {
        jdbc.update("DELETE FROM user_item WHERE UserId = ?", USER);
        jdbc.update("DELETE FROM user_item_command WHERE UserId = ?", USER);
        return ItemWriteTestFixture.create(jdbc, overflowCatalog());
    }

    /** 溢出用例用到的定义：{@code clamp}（默认与 LEDGER 形态）/ {@code reject} / {@code convert}（10:1 → 货币 1）。 */
    private static SimpleItemCatalog overflowCatalog() {
        return SimpleItemCatalog.of(
                ItemDefine.unlimited(ItemType.CURRENCY, 1),
                ItemDefine.unlimited(ItemType.PROP, 101),
                new ItemDefine(ItemType.PROP, 102, 10L, true),
                new ItemDefine(ItemType.CURRENCY, 2, 10L, true, ItemStorageMode.LEDGER,
                        ItemOverflowRule.CLAMP),
                new ItemDefine(ItemType.PROP, 104, 10L, true, ItemStorageMode.ROW,
                        ItemOverflowRule.REJECT),
                new ItemDefine(ItemType.PROP, 105, 10L, true, ItemStorageMode.ROW,
                        new ItemOverflowRule(ItemOverflowPolicy.CONVERT,
                                new ItemRef(ItemType.CURRENCY, 1), 10L)));
    }

    private static long balanceOf(ItemType type, int defineId) {
        return jdbc.queryLong("SELECT Amount FROM user_item WHERE UserId = ? AND ItemType = ?"
                + " AND DefineId = ?", USER, type.storageName(), defineId).orElse(0L);
    }

    private static long ledgerCountOf(ItemType type, int defineId) {
        return jdbc.queryLong("SELECT COUNT(*) FROM user_item_ledger WHERE UserId = ?"
                + " AND ItemType = ? AND DefineId = ?",
                USER, type.storageName(), defineId).orElse(0L);
    }

    private static long ledgerLongOf(ItemType type, int defineId, String column) {
        return jdbc.queryLong("SELECT " + column + " FROM user_item_ledger WHERE UserId = ?"
                + " AND ItemType = ? AND DefineId = ?",
                USER, type.storageName(), defineId).orElseThrow();
    }

    private static String ledgerTextOf(ItemType type, int defineId, String column) {
        return jdbc.queryString("SELECT " + column + " FROM user_item_ledger WHERE UserId = ?"
                + " AND ItemType = ? AND DefineId = ?",
                USER, type.storageName(), defineId).orElseThrow();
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