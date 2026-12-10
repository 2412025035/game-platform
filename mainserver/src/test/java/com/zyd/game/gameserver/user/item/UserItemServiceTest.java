package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.item.SimpleItemCatalog;

/**
 * {@link UserItemService} 的口径：<b>校验失败一个字节都不写、上限不可绕过、不足不可扣成负数</b>。
 *
 * <h2>为什么用假存储而不是真库</h2>
 * 这些断言都是「服务层有没有在写之前拦住」，与 SQL 无关。真库用例只验 SQL 形状
 * （同包的 {@code ItemSnapshotSourceTest}，缺省因无 {@code -Dplatform.db.properties} 而跳过），
 * 两者混在一起会让失败原因难分。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code validateGrant} 里的上限判断删掉 → {@link #grantRejectsWhenWouldExceedMax()} 红（并写到超出）；
 * 把「先校验后执行」改成边校验边写 → {@link #secondItemUndefinedWritesNothing()} 红。
 */
public class UserItemServiceTest {

    /** 进程内假存储：记录所有写调用，便于断言「一个字节都没写」。 */
    private static final class FakeStore implements ItemStore {

        private final Map<String, Long> amounts = new LinkedHashMap<>();

        private final List<String> writes = new java.util.ArrayList<>();

        @Override
        public Map<Integer, Long> read(long userId, ItemType type) {
            Map<Integer, Long> result = new LinkedHashMap<>();
            for (Map.Entry<String, Long> entry : amounts.entrySet()) {
                String[] parts = entry.getKey().split("\\|");
                if (Long.parseLong(parts[0]) == userId && parts[1].equals(type.storageName())) {
                    result.put(Integer.parseInt(parts[2]), entry.getValue());
                }
            }
            return result;
        }

        @Override
        public void add(long userId, ItemType type, int defineId, long amount) {
            writes.add("add " + type.storageName() + ":" + defineId + "x" + amount);
            String key = key(userId, type, defineId);
            amounts.merge(key, amount, Long::sum);
        }

        @Override
        public boolean subtract(long userId, ItemType type, int defineId, long amount) {
            writes.add("subtract " + type.storageName() + ":" + defineId + "x" + amount);
            String key = key(userId, type, defineId);
            Long current = amounts.get(key);
            if (current == null || current < amount) {
                return false;
            }
            amounts.put(key, current - amount);
            return true;
        }

        private static String key(long userId, ItemType type, int defineId) {
            return userId + "|" + type.storageName() + "|" + defineId;
        }

        long amount(long userId, ItemType type, int defineId) {
            return amounts.getOrDefault(key(userId, type, defineId), 0L);
        }
    }

    private final SimpleItemCatalog catalog = SimpleItemCatalog.of(
            ItemDefine.unlimited(ItemType.CURRENCY, 1),
            ItemDefine.unlimited(ItemType.PROP, 101),
            new ItemDefine(ItemType.PROP, 102, 10L, true),
            new ItemDefine(ItemType.PROP, 103, 0L, false));

    @Test
    public void grantAddsAmount() {
        FakeStore store = new FakeStore();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.CURRENCY, 1, 500), Item.of(ItemType.PROP, 101, 2))));

        assertEquals(ItemResult.SUCCESS, result);
        assertEquals(500L, store.amount(7L, ItemType.CURRENCY, 1));
        assertEquals(2L, store.amount(7L, ItemType.PROP, 101));
    }

    @Test
    public void unknownDefineWritesNothing() {
        FakeStore store = new FakeStore();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 999, 1))));

        assertEquals(ItemResult.DEFINE_NOT_EXIST, result);
        assertTrue("定义不存在时不能有任何写调用：" + store.writes, store.writes.isEmpty());
    }

    @Test
    public void secondItemUndefinedWritesNothing() {
        FakeStore store = new FakeStore();
        UserItemService service = new UserItemService(catalog, store);

        // 第一个合法、第二个未定义：这正是「边校验边写」会留下半成功的场景。
        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.CURRENCY, 1, 500), Item.of(ItemType.PROP, 999, 1))));

        assertEquals(ItemResult.DEFINE_NOT_EXIST, result);
        assertTrue("先校验后执行：第一个也不该写：" + store.writes, store.writes.isEmpty());
        assertEquals(0L, store.amount(7L, ItemType.CURRENCY, 1));
    }

    @Test
    public void disabledDefineIsRejected() {
        FakeStore store = new FakeStore();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 103, 1))));

        assertEquals(ItemResult.DEFINE_DISABLED, result);
        assertTrue(store.writes.isEmpty());
    }

    @Test
    public void grantRejectsWhenWouldExceedMax() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.PROP, 102, 8L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 102, 3))));

        assertEquals("8 + 3 > 上限 10：整笔拒绝", ItemResult.EXCEED_LIMIT, result);
        assertTrue("拒绝时不能把能塞进去的部分先写进去：" + store.writes, store.writes.isEmpty());
        assertEquals(8L, store.amount(7L, ItemType.PROP, 102));
    }

    @Test
    public void sameItemRepeatedInOneBatchIsMergedForLimitCheck() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.PROP, 102, 8L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store);

        // 两笔 2 各自看都没超（8+2=10），合起来 12 超限 —— 不合并就会漏判。
        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 102, 2), Item.of(ItemType.PROP, 102, 2))));

        assertEquals(ItemResult.EXCEED_LIMIT, result);
        assertTrue(store.writes.isEmpty());
    }

    @Test
    public void grantAllowsExactlyAtMax() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.PROP, 102, 8L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.grant(ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.PROP, 102, 2))));

        assertEquals(ItemResult.SUCCESS, result);
        assertEquals("正好到上限是允许的（> 才拒绝）", 10L, store.amount(7L, ItemType.PROP, 102));
    }

    @Test
    public void reduceSubtracts() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.CURRENCY, 1, 100L);
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.reduce(ItemChangeContext.ofGenerated(7L, ItemChangeReason.CONSUME,
                List.of(Item.of(ItemType.CURRENCY, 1, 30))));

        assertEquals(ItemResult.SUCCESS, result);
        assertEquals(70L, store.amount(7L, ItemType.CURRENCY, 1));
    }

    @Test
    public void reduceRejectsWhenNotEnoughAndWritesNothing() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.CURRENCY, 1, 100L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.reduce(ItemChangeContext.ofGenerated(7L, ItemChangeReason.CONSUME,
                List.of(Item.of(ItemType.CURRENCY, 1, 30), Item.of(ItemType.CURRENCY, 1, 80))));

        assertEquals("合并后 110 > 100：不足", ItemResult.NOT_ENOUGH, result);
        assertTrue("校验失败一个字节都不写：" + store.writes, store.writes.isEmpty());
        assertEquals(100L, store.amount(7L, ItemType.CURRENCY, 1));
    }

    @Test
    public void transferMovesAmount() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.CURRENCY, 1, 100L);
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.transfer(7L, 8L,
                ItemChangeContext.ofGenerated(7L, ItemChangeReason.TRANSFER, List.of(Item.of(ItemType.CURRENCY, 1, 40))),
                ItemChangeContext.ofGenerated(8L, ItemChangeReason.TRANSFER, List.of(Item.of(ItemType.CURRENCY, 1, 40))));

        assertEquals(ItemResult.SUCCESS, result);
        assertEquals(60L, store.amount(7L, ItemType.CURRENCY, 1));
        assertEquals(40L, store.amount(8L, ItemType.CURRENCY, 1));
    }

    @Test
    public void transferRejectsWhenSourceNotEnough() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.CURRENCY, 1, 10L);
        store.writes.clear();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.transfer(7L, 8L,
                ItemChangeContext.ofGenerated(7L, ItemChangeReason.TRANSFER, List.of(Item.of(ItemType.CURRENCY, 1, 40))),
                ItemChangeContext.ofGenerated(8L, ItemChangeReason.TRANSFER, List.of(Item.of(ItemType.CURRENCY, 1, 40))));

        assertEquals(ItemResult.NOT_ENOUGH, result);
        assertTrue("来源不足时目标也不该收到：" + store.writes, store.writes.isEmpty());
        assertEquals(0L, store.amount(8L, ItemType.CURRENCY, 1));
    }

    @Test
    public void transferToSelfIsRejected() {
        FakeStore store = new FakeStore();
        UserItemService service = new UserItemService(catalog, store);

        ItemResult result = service.transfer(7L, 7L,
                ItemChangeContext.ofGenerated(7L, ItemChangeReason.TRANSFER, List.of(Item.of(ItemType.CURRENCY, 1, 1))),
                ItemChangeContext.ofGenerated(7L, ItemChangeReason.TRANSFER, List.of(Item.of(ItemType.CURRENCY, 1, 1))));

        assertEquals(ItemResult.PARAM_ERROR, result);
        assertTrue(store.writes.isEmpty());
    }

    @Test
    public void holdingsGroupsByType() {
        FakeStore store = new FakeStore();
        store.add(7L, ItemType.CURRENCY, 1, 100L);
        store.add(7L, ItemType.PROP, 101, 3L);
        UserItemService service = new UserItemService(catalog, store);

        Map<ItemType, Map<Integer, Long>> holdings = service.holdings(7L);

        assertEquals("两种类型都要有（没有行时是空表，不是 null）", 2, holdings.size());
        assertEquals(100L, holdings.get(ItemType.CURRENCY).get(1).longValue());
        assertEquals(3L, holdings.get(ItemType.PROP).get(101).longValue());
        assertTrue("别人不会混进来", service.holdings(8L).get(ItemType.CURRENCY).isEmpty());
    }

    @Test
    public void holdingsRejectsNonPositiveUserId() {
        UserItemService service = new UserItemService(catalog, new FakeStore());
        try {
            service.holdings(0L);
            fail("userId 必须为正");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("userId"));
        }
    }

    @Test
    public void contextCannotBeExecutedTwice() {
        FakeStore store = new FakeStore();
        UserItemService service = new UserItemService(catalog, store);
        ItemChangeContext context = ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT,
                List.of(Item.of(ItemType.CURRENCY, 1, 1)));

        assertEquals(ItemResult.SUCCESS, service.grant(context));
        try {
            service.grant(context);
            fail("同一个上下文不能执行两次（否则一次请求会发两遍）");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("校验"));
        }
        assertEquals(1L, store.amount(7L, ItemType.CURRENCY, 1));
    }

    @Test
    public void invalidContextIsRejectedAtConstruction() {
        try {
            ItemChangeContext.ofGenerated(0L, ItemChangeReason.GM_GRANT, List.of(Item.of(ItemType.CURRENCY, 1, 1)));
            fail("userId 必须为正");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("userId"));
        }
        try {
            ItemChangeContext.ofGenerated(7L, "gm_grant", List.of(Item.of(ItemType.CURRENCY, 1, 1)));
            fail("原因必须是大写下划线（小写会让统计口径分裂）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("大写"));
        }
        try {
            ItemChangeContext.ofGenerated(7L, ItemChangeReason.GM_GRANT, List.of());
            fail("空变更没有意义");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("至少"));
        }
    }

    @Test
    public void changeSetIdMustComeFromCaller() {
        List<Item> items = List.of(Item.of(ItemType.CURRENCY, 1, 1));
        for (String bad : new String[] {null, "", "   "}) {
            try {
                ItemChangeContext.of(7L, ItemChangeReason.GM_GRANT, bad, items);
                fail("服务端不能自己造命令身份：给了「" + bad + "」也照样执行 = 重试变新命令");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("changeSetId 必须由调用方给出"));
            }
        }
    }

    @Test
    public void changeSetIdFormIsChecked() {
        List<Item> items = List.of(Item.of(ItemType.CURRENCY, 1, 1));
        for (String bad : new String[] {"cmd 1", "cmd/1", "命令1", "a".repeat(65)}) {
            try {
                ItemChangeContext.of(7L, ItemChangeReason.GM_GRANT, bad, items);
                fail("非法形态必须拒绝：「" + bad + "」");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("[A-Za-z0-9._:-]"));
            }
        }
        // 合法形态：UUID / 业务单号 / 环境:用户:单号 复合形态都要能过
        for (String good : new String[] {"550e8400-e29b-41d4-a716-446655440000", "GM20261126001",
                "prod:10086:ORDER_9527", "a".repeat(64)}) {
            assertEquals(good, ItemChangeContext.of(7L, ItemChangeReason.GM_GRANT, good, items).changeSetId());
        }
    }

    @Test
    public void itemAmountMustBePositive() {
        try {
            Item.of(ItemType.CURRENCY, 1, 0);
            fail("数量必须为正（要减少走 reduce）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("reduce"));
        }
    }

    @Test
    public void itemTypeStorageNameRoundTrips() {
        for (ItemType type : ItemType.values()) {
            assertEquals(type, ItemType.ofStorageName(type.storageName()));
        }
        try {
            ItemType.ofStorageName("unknown");
            fail("未知类型必须抛（数据写坏时要响）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("unknown"));
        }
    }

    @Test
    public void duplicateDefineInCatalogIsRejected() {
        try {
            SimpleItemCatalog.of(ItemDefine.unlimited(ItemType.PROP, 1),
                    ItemDefine.unlimited(ItemType.PROP, 1));
            fail("同一个定义 id 配两次：谁生效取决于顺序");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("重复"));
        }
    }

    @Test
    public void unlimitedDefineDoesNotReadStore() {
        // 无上限的物品不该读库：这里用一个「一读就抛」的存储来钉住。
        ItemStore noReads = new ItemStore() {
            @Override
            public Map<Integer, Long> read(long userId, ItemType type) {
                throw new AssertionError("无上限的物品不应该读持有表");
            }

            @Override
            public void add(long userId, ItemType type, int defineId, long amount) {
            }

            @Override
            public boolean subtract(long userId, ItemType type, int defineId, long amount) {
                return true;
            }
        };

        ItemResult result = new UserItemService(catalog, noReads).grant(ItemChangeContext.ofGenerated(7L,
                ItemChangeReason.GM_GRANT, List.of(Item.of(ItemType.CURRENCY, 1, 1))));

        assertEquals(ItemResult.SUCCESS, result);
    }
}
