package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemOverflowRule;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemStorageMode;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.item.SimpleItemCatalog;

/**
 * {@link UserItemService} 的<b>余额 + 命令记录 + 审计</b>语义（2026-11-26 定案）：
 * <ul>
 *   <li>余额永远写余额表（权威）；</li>
 *   <li><b>每条命令都记命令记录</b>（判重依据，与形态无关）；</li>
 *   <li>只有声明 LEDGER 的物品额外记审计流水。</li>
 * </ul>
 */
public class UserItemServiceStorageModeTest {

    /** 余额表（权威）。 */
    private static final class FakeRowStore implements ItemStore {

        private final Map<String, Long> amounts = new LinkedHashMap<>();

        private final List<String> writes = new ArrayList<>();

        @Override
        public Map<Integer, Long> read(long userId, ItemType type) {
            Map<Integer, Long> result = new LinkedHashMap<>();
            String prefix = type.storageName() + "|";
            amounts.forEach((key, amount) -> {
                if (key.startsWith(prefix)) {
                    result.put(Integer.parseInt(key.substring(prefix.length())), amount);
                }
            });
            return result;
        }

        @Override
        public void add(long userId, ItemType type, int defineId, long amount) {
            writes.add("add " + key(type, defineId) + "x" + amount);
            amounts.merge(key(type, defineId), amount, Long::sum);
        }

        @Override
        public boolean subtract(long userId, ItemType type, int defineId, long amount) {
            writes.add("subtract " + key(type, defineId) + "x" + amount);
            Long current = amounts.get(key(type, defineId));
            if (current == null || current < amount) {
                return false;
            }
            amounts.put(key(type, defineId), current - amount);
            return true;
        }

        void put(ItemType type, int defineId, long amount) {
            amounts.put(key(type, defineId), amount);
        }

        @Override
        public boolean applyDeltas(long userId, Map<ItemType, Map<Integer, Long>> deltas,
                                   boolean allowOverdraft) {
            for (Map.Entry<ItemType, Map<Integer, Long>> byType : deltas.entrySet()) {
                for (Map.Entry<Integer, Long> entry : byType.getValue().entrySet()) {
                    long current = amounts.getOrDefault(key(byType.getKey(), entry.getKey()), 0L);
                    if (!allowOverdraft && entry.getValue() < 0 && current < -entry.getValue()) {
                        return false;
                    }
                }
            }
            deltas.forEach((type, byType) -> byType.forEach((defineId, delta) -> {
                writes.add((delta > 0 ? "add " : "subtract ") + key(type, defineId) + "x" + Math.abs(delta));
                amounts.merge(key(type, defineId), delta, Long::sum);
            }));
            return true;
        }

        long amount(ItemType type, int defineId) {
            return amounts.getOrDefault(key(type, defineId), 0L);
        }

        static String key(ItemType type, int defineId) {
            return type.storageName() + "|" + defineId;
        }
    }

    /** 审计流水：只记「命令 id → 命令」。 */
    private static final class FakeAuditStore implements ItemAuditStore {

        private final Map<String, ItemCommand> recorded = new LinkedHashMap<>();

        @Override
        public void record(ItemCommand command) {
            recorded.put(command.commandId(), command);
        }

        @Override
        public void recordAll(List<ItemCommand> commands) {
            commands.forEach(this::record);
        }
    }

    /** 命令记录：判重与结果。 */
    private static final class FakeRecordStore implements ItemCommandRecordStore {

        private final Map<String, Record> records = new LinkedHashMap<>();

        @Override
        public Optional<Record> find(long userId, String commandId) {
            Record record = records.get(commandId);
            return record != null && record.userId() == userId ? Optional.of(record) : Optional.empty();
        }

        @Override
        public void save(Record record) {
            records.put(record.commandId(), record);
        }

        @Override
        public void saveAll(List<Record> records) {
            records.forEach(this::save);
        }
    }

    /** ROW：currency 1；LEDGER：currency 2（不限）、currency 3（上限 100）、prop 11。 */
    private static final SimpleItemCatalog CATALOG = SimpleItemCatalog.of(
            ItemDefine.unlimited(ItemType.CURRENCY, 1),
            ledger(ItemType.CURRENCY, 2, 0L),
            ledger(ItemType.CURRENCY, 3, 100L),
            ItemDefine.unlimited(ItemType.PROP, 10),
            ledger(ItemType.PROP, 11, 0L));

    private static ItemDefine ledger(ItemType type, int id, long maxAmount) {
        return new ItemDefine(type, id, maxAmount, true, ItemStorageMode.LEDGER, ItemOverflowRule.CLAMP);
    }

    private final FakeRowStore balance = new FakeRowStore();

    private final FakeAuditStore audit = new FakeAuditStore();

    private final FakeRecordStore records = new FakeRecordStore();

    private final UserItemService service = new UserItemService(CATALOG, balance, audit, records);

    private static ItemChangeContext grant(long userId, Item... items) {
        return ItemChangeContext.ofGenerated(userId, ItemChangeReason.GM_GRANT, List.of(items));
    }

    private static ItemChangeContext reduce(long userId, Item... items) {
        return ItemChangeContext.ofGenerated(userId, ItemChangeReason.CONSUME, List.of(items));
    }

    @Test
    public void 形态R的物品写余额并记命令但不记流水() {
        assertEquals(ItemResult.SUCCESS, service.grant(grant(7L, Item.of(ItemType.CURRENCY, 1, 10))));

        assertEquals(10L, balance.amount(ItemType.CURRENCY, 1));
        assertEquals("判重与形态无关：每条命令都要有记录", 1, records.records.size());
        assertTrue("形态 R 不该有审计流水：" + audit.recorded.keySet(), audit.recorded.isEmpty());
    }

    @Test
    public void 同一条命令重试不重复写余额() {
        assertEquals(ItemResult.SUCCESS, service.grant(ItemChangeContext.of(7L, ItemChangeReason.GM_GRANT,
                "cmd-1", List.of(Item.of(ItemType.CURRENCY, 1, 5)))));
        assertEquals(ItemResult.SUCCESS, service.grant(ItemChangeContext.of(7L, ItemChangeReason.GM_GRANT,
                "cmd-1", List.of(Item.of(ItemType.CURRENCY, 1, 5)))));

        assertEquals("余额只加一次（形态 R 也靠命令记录挡住）", 5L, balance.amount(ItemType.CURRENCY, 1));
        assertEquals(1, records.records.size());
    }

    @Test
    public void 形态L的物品余额流水与命令都写() {
        assertEquals(ItemResult.SUCCESS, service.grant(grant(7L, Item.of(ItemType.CURRENCY, 2, 50))));

        assertEquals(50L, balance.amount(ItemType.CURRENCY, 2));
        assertEquals(1, audit.recorded.size());
        assertEquals(1, records.records.size());
    }

    @Test
    public void 同一个命令身份换了载荷时抛冲突() {
        assertEquals(ItemResult.SUCCESS, service.grant(ItemChangeContext.of(7L, ItemChangeReason.GM_GRANT,
                "cmd-1", List.of(Item.of(ItemType.CURRENCY, 1, 5)))));

        try {
            service.grant(ItemChangeContext.of(7L, ItemChangeReason.GM_GRANT,
                    "cmd-1", List.of(Item.of(ItemType.CURRENCY, 1, 6))));
            fail("应当报冲突");
        } catch (ItemCommandConflictException e) {
            assertEquals("cmd-1", e.commandId());
        }
        assertEquals("冲突时不能再加一次", 5L, balance.amount(ItemType.CURRENCY, 1));
    }

    @Test
    public void 混用两种形态都写余额而流水只记审计项() {
        assertEquals(ItemResult.SUCCESS, service.grant(grant(7L,
                Item.of(ItemType.CURRENCY, 1, 1), Item.of(ItemType.CURRENCY, 2, 2))));

        assertEquals(1L, balance.amount(ItemType.CURRENCY, 1));
        assertEquals(2L, balance.amount(ItemType.CURRENCY, 2));
        ItemCommand command = audit.recorded.values().iterator().next();
        assertEquals("流水里只该有审计物品：", 1, command.deltas().size());
        assertEquals(2, command.deltas().get(0).defineId());
        assertEquals("命令记录只有一条（覆盖整条命令）", 1, records.records.size());
    }

    @Test
    public void 上限读的是余额表() {
        balance.put(ItemType.CURRENCY, 3, 90L);

        // 余额表里已经有 90，应发 20 只能进 10：上限是拿余额表的 90 算出来的。
        assertEquals(ItemResult.SUCCESS, service.grant(grant(7L, Item.of(ItemType.CURRENCY, 3, 20))));
        assertEquals(100L, balance.amount(ItemType.CURRENCY, 3));

        ItemCommand command = audit.recorded.values().iterator().next();
        assertEquals("流水记的是实发 10，不是应发 20", 10L, command.deltas().get(0).delta());
        assertEquals(1, records.records.size());
    }

    @Test
    public void 扣减不足返回NOT_ENOUGH且不记账() {
        balance.put(ItemType.CURRENCY, 2, 5L);

        assertEquals(ItemResult.NOT_ENOUGH, service.reduce(reduce(7L, Item.of(ItemType.CURRENCY, 2, 10))));
        assertTrue(audit.recorded.isEmpty());
        assertTrue(records.records.isEmpty());
        assertEquals(5L, balance.amount(ItemType.CURRENCY, 2));
    }

    @Test
    public void 追缴可以扣成负数并记命令() {
        balance.put(ItemType.CURRENCY, 2, 5L);
        ItemChangeContext context = ItemChangeContext.of(7L, ItemChangeReason.RECLAIM,
                "reclaim-overdraft", List.of(Item.of(ItemType.CURRENCY, 2, 8)), "gm-alice");

        assertEquals("追缴必须能扣下去", ItemResult.SUCCESS, service.reduce(context));

        assertEquals("扣成负数 = 欠款", -3L, balance.amount(ItemType.CURRENCY, 2));
        assertEquals("追缴也是正常命令：判重记录必须落", 1, records.records.size());
        assertEquals("负数可解释：流水里有这条 -8", -8L,
                audit.recorded.values().iterator().next().deltas().get(0).delta());
    }

    @Test
    public void 正常消耗不允许透支() {
        balance.put(ItemType.CURRENCY, 2, 5L);
        ItemChangeContext context = ItemChangeContext.ofGenerated(7L, ItemChangeReason.CONSUME,
                List.of(Item.of(ItemType.CURRENCY, 2, 8)));

        assertEquals(ItemResult.NOT_ENOUGH, service.reduce(context));
        assertEquals("正常消耗不足时余额不能变", 5L, balance.amount(ItemType.CURRENCY, 2));
        assertTrue(records.records.isEmpty());
    }

    @Test
    public void 扣减成功写余额并记负增量() {
        balance.put(ItemType.CURRENCY, 2, 30L);

        assertEquals(ItemResult.SUCCESS, service.reduce(reduce(7L, Item.of(ItemType.CURRENCY, 2, 10))));

        assertEquals(20L, balance.amount(ItemType.CURRENCY, 2));
        ItemCommand command = audit.recorded.values().iterator().next();
        assertEquals(-10L, command.deltas().get(0).delta());
    }

    @Test
    public void 没有装配审计存储时抛() {
        UserItemService noAudit = new UserItemService(CATALOG, balance, null, records);

        try {
            noAudit.grant(grant(7L, Item.of(ItemType.CURRENCY, 2, 1)));
            fail("应当报错");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("ItemAuditStore"));
        }
    }

    @Test
    public void 没有装配命令记录时抛() {
        UserItemService noRecords = new UserItemService(CATALOG, balance, audit, null);

        try {
            noRecords.grant(grant(7L, Item.of(ItemType.CURRENCY, 2, 1)));
            fail("应当报错");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("ItemCommandRecordStore"));
        }
    }

    @Test
    public void holdings只读余额表不读流水也不读命令记录() {
        balance.put(ItemType.CURRENCY, 1, 10L);
        audit.record(new ItemCommand("cmd-1", 7L, ItemChangeReason.GM_GRANT,
                List.of(new ItemCommand.Delta(ItemType.CURRENCY, 2, 5))));
        records.save(new ItemCommandRecordStore.Record("cmd-1", 7L, "d", "SUCCESS", 1L, "", ""));

        Map<Integer, Long> currency = service.holdings(7L).get(ItemType.CURRENCY);

        assertEquals(10L, currency.get(1).longValue());
        assertNull("流水不是余额：", currency.get(2));
    }

    @Test
    public void 转移按各自形态执行() {
        balance.put(ItemType.CURRENCY, 1, 20L);

        ItemResult result = service.transfer(7L, 8L,
                reduce(7L, Item.of(ItemType.CURRENCY, 1, 20)),
                grant(8L, Item.of(ItemType.CURRENCY, 2, 20)));

        assertEquals(ItemResult.SUCCESS, result);
        assertEquals(0L, balance.amount(ItemType.CURRENCY, 1));
        assertEquals(20L, balance.amount(ItemType.CURRENCY, 2));
        assertEquals(1, audit.recorded.size());
        assertEquals("两侧各一条命令记录", 2, records.records.size());
        assertFalse("writes=" + balance.writes, balance.writes.isEmpty());
    }
}
