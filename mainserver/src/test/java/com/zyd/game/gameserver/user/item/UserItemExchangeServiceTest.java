package com.zyd.game.gameserver.user.item;

import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemOverflowRule;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemStorageMode;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.item.SimpleItemCatalog;
import org.junit.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.Assert.*;

/**
 * {@link UserItemExchangeService} 的语义：<b>扣与发是两条各自幂等的命令</b>。
 *
 * <p>用例围绕四件事，每一件都是「如果实现走偏，玩家资产就会对不上」的形态：
 * <ul>
 *   <li><b>不凭空增减</b>：成功兑换之后扣了多少、发了多少，都能在命令记录里找到；</li>
 *   <li><b>失败不写</b>：余额不足 / 发放定义有问题时，一个字节都没写（否则重试就会重复）；</li>
 *   <li><b>重试闭合</b>：扣了没发的半成品，按同一单号重试<b>只补发、不重复扣</b>；</li>
 *   <li><b>单号不换载荷</b>：同一单号配两份清单被拒（否则判重形同虚设）。</li>
 * </ul>
 */
public class UserItemExchangeServiceTest {

    /**
     * currency 1 = 金币（不限）；currency 2 = 宝石（不限）；currency 3 = 上限 5 且<b>整笔拒收</b>；prop 10 / 11（11 停用）。
     */
    private static final SimpleItemCatalog CATALOG = SimpleItemCatalog.of(
            ItemDefine.unlimited(ItemType.CURRENCY, 1),
            ItemDefine.unlimited(ItemType.CURRENCY, 2),
            new ItemDefine(ItemType.CURRENCY, 3, 5L, true, ItemStorageMode.ROW, ItemOverflowRule.REJECT),
            ItemDefine.unlimited(ItemType.PROP, 10),
            ItemDefine.unlimited(ItemType.PROP, 11).disabled());
    private final FakeStore store = new FakeStore();
    private final FakeRecordStore records = new FakeRecordStore();
    private final UserItemService itemService = new UserItemService(CATALOG, store, null, records);
    private final UserItemExchangeService exchange =
            new UserItemExchangeService(CATALOG, itemService, records);

    @Test
    public void 兑换先扣后发且两步各留一条命令记录() {
        store.put(ItemType.CURRENCY, 1, 100);

        ItemExchangeResult result = exchange.exchange(7L, "act:summer:001",
                List.of(Item.of(ItemType.CURRENCY, 1, 100)),
                List.of(Item.of(ItemType.CURRENCY, 2, 1)));

        assertEquals(ItemExchangeResult.Outcome.COMPLETE, result.outcome());
        assertTrue(result.complete());
        assertFalse(result.nothingWritten());
        assertEquals(ItemResult.SUCCESS, result.deduct());
        assertEquals(ItemResult.SUCCESS, result.grant());

        assertEquals(0L, store.amount(ItemType.CURRENCY, 1));
        assertEquals(1L, store.amount(ItemType.CURRENCY, 2));
        assertEquals(List.of("subtract " + FakeStore.key(ItemType.CURRENCY, 1) + "x100",
                "add " + FakeStore.key(ItemType.CURRENCY, 2) + "x1"), store.writes);

        // 扣与发是两条独立的持久事实 —— 「不凭空增减」的唯一可查证据。
        assertTrue(records.contains(7L, "act:summer:001:d"));
        assertTrue(records.contains(7L, "act:summer:001:g"));
        assertEquals(2, records.size());
    }

    @Test
    public void 持有不足时一个字节都没写() {
        store.put(ItemType.CURRENCY, 1, 50);

        ItemExchangeResult result = exchange.exchange(7L, "ex-not-enough",
                List.of(Item.of(ItemType.CURRENCY, 1, 100)),
                List.of(Item.of(ItemType.CURRENCY, 2, 1)));

        assertEquals(ItemExchangeResult.Outcome.NOT_ENOUGH, result.outcome());
        assertTrue(result.nothingWritten());
        assertEquals(ItemResult.NOT_ENOUGH, result.deduct());
        // 扣都没走通，发放根本没执行 —— null 表示「没执行」，不是「成功」。
        assertNull(result.grant());

        assertEquals(50L, store.amount(ItemType.CURRENCY, 1));
        assertEquals(0L, store.amount(ItemType.CURRENCY, 2));
        assertEquals(0, store.writeCount());
        assertEquals(0, records.size());
    }

    @Test
    public void 扣了没发的半成品按同一单号重试只补发不重复扣() {
        store.put(ItemType.CURRENCY, 1, 100);

        // 模拟「扣减那一步早前已经成功、进程随后崩了」：直接用扣减命令 id 记一笔账。
        // 新版 :d 保存整单摘要，因此恢复时能证明发放清单没有被换过。
        String deductId = UserItemExchangeService.deductCommandId("ex-resume");
        List<Item> deduct = List.of(Item.of(ItemType.CURRENCY, 1, 100));
        List<Item> grant = List.of(Item.of(ItemType.CURRENCY, 2, 1));
        assertEquals(ItemResult.SUCCESS, itemService.reduce(ItemChangeContext.of(7L,
                ItemChangeReason.EXCHANGE, deductId, deduct), exchangeDigest(7L, deduct, grant)));

        ItemExchangeResult result = exchange.exchange(7L, "ex-resume",
                List.of(Item.of(ItemType.CURRENCY, 1, 100)),
                List.of(Item.of(ItemType.CURRENCY, 2, 1)));

        assertEquals(ItemExchangeResult.Outcome.COMPLETE, result.outcome());
        // 扣减那一步是早前完成的，这次只是「没重新求值、直接认账」。
        assertEquals(ItemResult.SUCCESS, result.deduct());
        assertEquals(ItemResult.SUCCESS, result.grant());

        assertEquals(0L, store.amount(ItemType.CURRENCY, 1));
        assertEquals(1L, store.amount(ItemType.CURRENCY, 2));
        // 只有最早那次扣减真正改了余额：重试补的是发放。
        assertEquals(2, store.writeCount());
    }

    @Test
    public void 整单重试不再重复扣发() {
        store.put(ItemType.CURRENCY, 1, 100);
        List<Item> deduct = List.of(Item.of(ItemType.CURRENCY, 1, 100));
        List<Item> grant = List.of(Item.of(ItemType.CURRENCY, 2, 1));

        assertEquals(ItemExchangeResult.Outcome.COMPLETE,
                exchange.exchange(7L, "ex-replay", deduct, grant).outcome());
        assertEquals(ItemExchangeResult.Outcome.COMPLETE,
                exchange.exchange(7L, "ex-replay", deduct, grant).outcome());

        assertEquals(0L, store.amount(ItemType.CURRENCY, 1));
        assertEquals(1L, store.amount(ItemType.CURRENCY, 2));
        assertEquals(2, store.writeCount());
        assertEquals(2, records.size());
    }

    @Test
    public void 已完成单子不会因定义后来停用而变成扣了没发() {
        store.put(ItemType.CURRENCY, 1, 100);
        List<Item> deduct = List.of(Item.of(ItemType.CURRENCY, 1, 100));
        List<Item> grant = List.of(Item.of(ItemType.CURRENCY, 2, 1));
        assertEquals(ItemExchangeResult.Outcome.COMPLETE,
                exchange.exchange(7L, "ex-after-disable", deduct, grant).outcome());

        // 发放物品在「之后」被停用（配置换了 / 服务重启加载了新目录）：同一单号重试必须仍报完成。
        // 走预检的话会把一笔早已做完的兑换报成 DEDUCTED_ONLY，玩家会被重复要求补偿。
        SimpleItemCatalog disabledGrant = SimpleItemCatalog.of(
                ItemDefine.unlimited(ItemType.CURRENCY, 1),
                ItemDefine.unlimited(ItemType.CURRENCY, 2).disabled());
        UserItemExchangeService reloaded = new UserItemExchangeService(disabledGrant,
                new UserItemService(disabledGrant, store, null, records), records);

        ItemExchangeResult retried = reloaded.exchange(7L, "ex-after-disable", deduct, grant);
        assertEquals(ItemExchangeResult.Outcome.COMPLETE, retried.outcome());
        assertEquals(ItemResult.SUCCESS, retried.grant());
        assertEquals(0L, store.amount(ItemType.CURRENCY, 1));
        assertEquals(1L, store.amount(ItemType.CURRENCY, 2));
    }

    @Test
    public void 发放被拒时扣减不回滚并如实回报扣了没发() {
        store.put(ItemType.CURRENCY, 1, 100);
        // 宝石 3 上限 5 且策略是 reject：玩家已满，这一件发不出去。
        store.put(ItemType.CURRENCY, 3, 5);
        List<Item> deduct = List.of(Item.of(ItemType.CURRENCY, 1, 100));
        List<Item> grant = List.of(Item.of(ItemType.CURRENCY, 3, 1));

        ItemExchangeResult result = exchange.exchange(7L, "ex-grant-rejected", deduct, grant);

        assertEquals(ItemExchangeResult.Outcome.DEDUCTED_ONLY, result.outcome());
        // 「扣了没发」不是「什么都没发生」—— 折成失败会掩盖玩家少了东西。
        assertFalse(result.nothingWritten());
        assertEquals(ItemResult.SUCCESS, result.deduct());
        assertEquals(ItemResult.EXCEED_LIMIT, result.grant());

        assertEquals(0L, store.amount(ItemType.CURRENCY, 1));
        assertEquals(5L, store.amount(ItemType.CURRENCY, 3));
        // 扣减已记账，发放没有记录。
        assertTrue(records.contains(7L, "ex-grant-rejected:d"));
        assertFalse(records.contains(7L, "ex-grant-rejected:g"));

        // 重试仍是「扣了没发」，但**不会重复扣**：那一步有命令记录。
        ItemExchangeResult retried = exchange.exchange(7L, "ex-grant-rejected", deduct, grant);
        assertEquals(ItemExchangeResult.Outcome.DEDUCTED_ONLY, retried.outcome());
        assertEquals(ItemResult.EXCEED_LIMIT, retried.grant());
        assertEquals(0L, store.amount(ItemType.CURRENCY, 1));
        assertEquals(1, store.writeCount());
    }

    @Test
    public void 发放定义不存在时在扣减之前挡住() {
        store.put(ItemType.CURRENCY, 1, 100);

        ItemExchangeResult result = exchange.exchange(7L, "ex-bad-define",
                List.of(Item.of(ItemType.CURRENCY, 1, 100)),
                List.of(Item.of(ItemType.PROP, 99, 1)));

        assertEquals(ItemExchangeResult.Outcome.REJECTED, result.outcome());
        assertTrue(result.nothingWritten());
        assertEquals(ItemResult.DEFINE_NOT_EXIST, result.grant());
        assertNull(result.deduct());

        // 配置错误重试无用，所以必须在扣减之前拦住 —— 否则玩家白扣。
        assertEquals(100L, store.amount(ItemType.CURRENCY, 1));
        assertEquals(0, store.writeCount());
        assertEquals(0, records.size());
    }

    @Test
    public void 发放定义停用时同样在扣减之前挡住() {
        store.put(ItemType.CURRENCY, 1, 100);

        ItemExchangeResult result = exchange.exchange(7L, "ex-disabled-define",
                List.of(Item.of(ItemType.CURRENCY, 1, 100)),
                List.of(Item.of(ItemType.PROP, 11, 1)));

        assertEquals(ItemExchangeResult.Outcome.REJECTED, result.outcome());
        assertEquals(ItemResult.DEFINE_DISABLED, result.grant());
        assertEquals(100L, store.amount(ItemType.CURRENCY, 1));
        assertEquals(0, store.writeCount());
    }

    @Test
    public void 同一单号换载荷被拒() {
        store.put(ItemType.CURRENCY, 1, 100);
        assertEquals(ItemExchangeResult.Outcome.COMPLETE, exchange.exchange(7L, "ex-swap",
                List.of(Item.of(ItemType.CURRENCY, 1, 100)),
                List.of(Item.of(ItemType.CURRENCY, 2, 1))).outcome());

        assertThrows(ItemCommandConflictException.class, () -> exchange.exchange(7L, "ex-swap",
                List.of(Item.of(ItemType.CURRENCY, 1, 50)),
                List.of(Item.of(ItemType.CURRENCY, 2, 1))));
    }

    @Test
    public void 扣了没发时更换发放清单也被拒绝且不补发() {
        store.put(ItemType.CURRENCY, 1, 100);
        List<Item> deduct = List.of(Item.of(ItemType.CURRENCY, 1, 100));
        List<Item> originalGrant = List.of(Item.of(ItemType.CURRENCY, 2, 1));

        // 真实的半成品：第一次发放因上限被拒，:d 已保存整单摘要、:g 不存在。
        store.put(ItemType.CURRENCY, 3, 5);
        assertEquals(ItemExchangeResult.Outcome.DEDUCTED_ONLY,
                exchange.exchange(7L, "ex-swap-grant", deduct,
                        List.of(Item.of(ItemType.CURRENCY, 3, 1))).outcome());

        assertThrows(ItemCommandConflictException.class, () -> exchange.exchange(7L, "ex-swap-grant",
                deduct, originalGrant));
        assertEquals("冲突时不能补发新清单", 0L, store.amount(ItemType.CURRENCY, 2));
        assertEquals(5L, store.amount(ItemType.CURRENCY, 3));
        assertFalse(records.contains(7L, "ex-swap-grant:g"));
        assertEquals("只有最初的扣减真正写过余额", 1, store.writeCount());
    }

    @Test
    public void 旧版仅扣减摘要的未完成单停止自动补发() {
        store.put(ItemType.CURRENCY, 1, 100);
        List<Item> deduct = List.of(Item.of(ItemType.CURRENCY, 1, 100));
        String deductId = UserItemExchangeService.deductCommandId("ex-legacy-resume");

        // 旧实现的 :d 只覆盖扣减侧。它无法证明原本要发什么，不能在重试时接受任意 grant 清单。
        assertEquals(ItemResult.SUCCESS, itemService.reduce(ItemChangeContext.of(7L,
                ItemChangeReason.EXCHANGE, deductId, deduct)));

        assertThrows(IllegalStateException.class, () -> exchange.exchange(7L, "ex-legacy-resume",
                deduct, List.of(Item.of(ItemType.CURRENCY, 2, 1))));
        assertEquals(0L, store.amount(ItemType.CURRENCY, 2));
        assertFalse(records.contains(7L, "ex-legacy-resume:g"));
    }

    @Test
    public void 发放记录存在而扣减记录缺失时拒绝重做扣减() {
        // 只可能是数据被改动过：按时间清理时后写的不会先没。
        String grantId = UserItemExchangeService.grantCommandId("ex-orphan");
        String digest = ItemCommandDigests.digestOf(7L, ItemChangeReason.EXCHANGE,
                List.of(new ItemCommand.Delta(ItemType.CURRENCY, 2, 1L)));
        records.save(new ItemCommandRecordStore.Record(grantId, 7L, digest, "SUCCESS", 0L, "", ""));

        assertThrows(IllegalStateException.class, () -> exchange.exchange(7L, "ex-orphan",
                List.of(Item.of(ItemType.CURRENCY, 1, 100)),
                List.of(Item.of(ItemType.CURRENCY, 2, 1))));
        assertEquals(0L, store.amount(ItemType.CURRENCY, 1));
    }

    @Test
    public void 单号形态不合法在写之前就拒() {
        store.put(ItemType.CURRENCY, 1, 100);
        List<Item> deduct = List.of(Item.of(ItemType.CURRENCY, 1, 100));
        List<Item> grant = List.of(Item.of(ItemType.CURRENCY, 2, 1));

        // 62 个字符 + 2 个后缀 = 64，正好是 CommandId 的上限。
        String longest = "a".repeat(62);
        assertEquals(ItemExchangeResult.Outcome.COMPLETE,
                exchange.exchange(7L, longest, deduct, grant).outcome());

        // 63 个字符拼出来是 65，写库时才炸的话报错点会指向数据库而不是这里。
        String tooLong = "a".repeat(63);
        assertThrows(IllegalArgumentException.class, () -> exchange.exchange(7L, tooLong, deduct, grant));
        assertThrows(IllegalArgumentException.class,
                () -> UserItemExchangeService.deductCommandId(tooLong));
        assertThrows(IllegalArgumentException.class, () -> exchange.exchange(7L, " ", deduct, grant));
        assertThrows(IllegalArgumentException.class, () -> exchange.exchange(7L, "has space", deduct, grant));
        assertThrows(IllegalArgumentException.class,
                () -> exchange.exchange(7L, "ex-empty-deduct", List.of(), grant));
        assertThrows(IllegalArgumentException.class,
                () -> exchange.exchange(7L, "ex-empty-grant", deduct, List.of()));
    }

    /** 与 {@link UserItemExchangeService} 写入 :d 的整单摘要同口径（测试自行构造，避免只调被测私有路径）。 */
    private static String exchangeDigest(long userId, List<Item> deduct, List<Item> grant) {
        List<ItemCommand.Delta> d = new ArrayList<>();
        List<ItemCommand.Delta> g = new ArrayList<>();
        for (Item item : deduct) {
            d.add(new ItemCommand.Delta(item.type(), item.defineId(), -item.amount()));
        }
        for (Item item : grant) {
            g.add(new ItemCommand.Delta(item.type(), item.defineId(), item.amount()));
        }
        return ItemCommandDigests.digestOfExchange(userId, d, g);
    }

    /**
     * 余额表（权威）；{@code writes} 只记<b>真正生效</b>的写入。
     */
    private static final class FakeStore implements ItemStore {

        private final Map<String, Long> amounts = new LinkedHashMap<>();

        private final List<String> writes = new ArrayList<>();

        static String key(ItemType type, int defineId) {
            return type.storageName() + "|" + defineId;
        }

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
            amounts.merge(key(type, defineId), amount, Long::sum);
            writes.add("add " + key(type, defineId) + "x" + amount);
        }

        @Override
        public boolean subtract(long userId, ItemType type, int defineId, long amount) {
            Long current = amounts.get(key(type, defineId));
            if (current == null || current < amount) {
                return false;
            }
            amounts.put(key(type, defineId), current - amount);
            writes.add("subtract " + key(type, defineId) + "x" + amount);
            return true;
        }

        void put(ItemType type, int defineId, long amount) {
            amounts.put(key(type, defineId), amount);
        }

        long amount(ItemType type, int defineId) {
            return amounts.getOrDefault(key(type, defineId), 0L);
        }

        int writeCount() {
            return writes.size();
        }
    }

    /**
     * 命令记录：判重与结果。
     */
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

        boolean contains(long userId, String commandId) {
            return find(userId, commandId).isPresent();
        }

        int size() {
            return records.size();
        }
    }
}