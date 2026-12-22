package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.item.SimpleItemCatalog;
import com.zyd.game.misc.storage.PlatformWriteModes;
import com.zyd.game.misc.storage.snapshot.SnapshotEntry;
import com.zyd.game.misc.storage.snapshot.SnapshotSource;
import com.zyd.game.misc.storage.snapshot.SnapshotStore;

/**
 * {@link SnapshotItemStore}：<b>读与写都只碰缓存，落库由 flush 负责</b>。
 *
 * <p>它同时钉住扣减的语义变化：够不够看的是缓存（含未落盘），不是库。
 */
public class SnapshotItemStoreTest {

    @Before
    public void setUp() {
        PlatformWriteModes.ensureRegistered();
    }

    @After
    public void tearDown() {
        // 登记表是进程级的；本用例不改声明，不清理也不会影响别人。
    }

    @Test
    public void addAndSubtractOnlyTouchTheCache() {
        FakeSource source = new FakeSource();
        SnapshotStore<Long, ItemSnapshot> snapshots = new SnapshotStore<>("user_item", source);
        SnapshotItemStore store = new SnapshotItemStore(snapshots);

        store.add(7L, ItemType.CURRENCY, 1, 10L);
        assertEquals("写只进缓存", 0, source.writes.size());
        assertEquals(10L, store.read(7L, ItemType.CURRENCY).get(1).longValue());

        assertTrue(store.subtract(7L, ItemType.CURRENCY, 1, 4L));
        assertFalse("不够时必须返回 false（看的是缓存，不是库）",
                store.subtract(7L, ItemType.CURRENCY, 1, 7L));
        assertEquals(6L, store.read(7L, ItemType.CURRENCY).get(1).longValue());

        snapshots.flush();
        assertEquals("刷库后库里是最新绝对值", 6L, source.db.get(7L).get(1).longValue());
    }

    @Test
    public void addAllAppliesBatchInOneUpdate() {
        FakeSource source = new FakeSource();
        SnapshotStore<Long, ItemSnapshot> snapshots = new SnapshotStore<>("user_item", source);
        SnapshotItemStore store = new SnapshotItemStore(snapshots);

        store.addAll(7L, ItemType.CURRENCY, Map.of(1, 10L, 2, -3L));
        assertEquals(10L, store.read(7L, ItemType.CURRENCY).get(1).longValue());
        assertEquals(-3L, store.read(7L, ItemType.CURRENCY).get(2).longValue());
    }

    @Test
    public void failedBatchLeavesNoEarlierItemAndDoesNotAdvanceRevision() {
        FakeSource source = new FakeSource();
        SnapshotStore<Long, ItemSnapshot> snapshots = new SnapshotStore<>("user_item", source);
        SnapshotItemStore store = new SnapshotItemStore(snapshots);
        store.add(7L, ItemType.CURRENCY, 1, 100L);
        store.add(7L, ItemType.PROP, 2, 1L);
        long before = snapshots.getVersioned(7L).version();

        Map<ItemType, Map<Integer, Long>> deltas = new LinkedHashMap<>();
        deltas.put(ItemType.CURRENCY, Map.of(1, -40L));
        deltas.put(ItemType.PROP, Map.of(2, -2L));

        assertFalse("第二项不足必须让整批失败", store.applyDeltas(7L, deltas));
        assertEquals("第一项不能在第二项失败前被扣掉", 100L,
                store.read(7L, ItemType.CURRENCY).get(1).longValue());
        assertEquals(1L, store.read(7L, ItemType.PROP).get(2).longValue());
        assertEquals("失败的批量不能发布新快照版本", before,
                snapshots.getVersioned(7L).version());
    }

    @Test
    public void successfulCrossTypeBatchPublishesOneSnapshotVersion() {
        FakeSource source = new FakeSource();
        SnapshotStore<Long, ItemSnapshot> snapshots = new SnapshotStore<>("user_item", source);
        SnapshotItemStore store = new SnapshotItemStore(snapshots);

        Map<ItemType, Map<Integer, Long>> deltas = new LinkedHashMap<>();
        deltas.put(ItemType.CURRENCY, Map.of(1, 100L));
        deltas.put(ItemType.PROP, Map.of(42, 3L));

        assertTrue(store.applyDeltas(7L, deltas));
        assertEquals(100L, store.read(7L, ItemType.CURRENCY).get(1).longValue());
        assertEquals(3L, store.read(7L, ItemType.PROP).get(42).longValue());
        assertEquals("跨类型整批只发布一次状态更新", 1L,
                snapshots.getVersioned(7L).version());
    }

    @Test
    public void userItemServiceUsesOneAtomicBatchForMultiTypeReduce() {
        FakeSource source = new FakeSource();
        SnapshotStore<Long, ItemSnapshot> snapshots = new SnapshotStore<>("user_item", source);
        SnapshotItemStore store = new SnapshotItemStore(snapshots);
        store.add(7L, ItemType.CURRENCY, 1, 100L);
        store.add(7L, ItemType.PROP, 2, 5L);
        long before = snapshots.getVersioned(7L).version();

        SimpleItemCatalog catalog = SimpleItemCatalog.of(
                ItemDefine.unlimited(ItemType.CURRENCY, 1),
                ItemDefine.unlimited(ItemType.PROP, 2));
        UserItemService service = new UserItemService(catalog, store);
        ItemResult result = service.reduce(ItemChangeContext.ofGenerated(7L, ItemChangeReason.CONSUME,
                List.of(Item.of(ItemType.CURRENCY, 1, 40L),
                        Item.of(ItemType.PROP, 2, 1L))));

        assertEquals(ItemResult.SUCCESS, result);
        assertEquals(60L, store.read(7L, ItemType.CURRENCY).get(1).longValue());
        assertEquals(4L, store.read(7L, ItemType.PROP).get(2).longValue());
        assertEquals("一条多类型命令只发布一次用户快照", before + 1L,
                snapshots.getVersioned(7L).version());
    }

    @Test
    public void readOfUnknownUserIsEmpty() {
        FakeSource source = new FakeSource();
        SnapshotItemStore store = new SnapshotItemStore(new SnapshotStore<>("user_item", source));
        assertTrue(store.read(404L, ItemType.CURRENCY).isEmpty());
    }

    @Test
    public void normalConsumeCannotGoNegative() {
        FakeSource source = new FakeSource();
        SnapshotItemStore store = new SnapshotItemStore(new SnapshotStore<>("user_item", source));
        store.add(7L, ItemType.CURRENCY, 1, 5L);
        UserItemService service = new UserItemService(
                SimpleItemCatalog.of(ItemDefine.unlimited(ItemType.CURRENCY, 1)), store);

        ItemResult result = service.reduce(ItemChangeContext.ofGenerated(7L, ItemChangeReason.CONSUME,
                List.of(Item.of(ItemType.CURRENCY, 1, 10L))));

        assertEquals(ItemResult.NOT_ENOUGH, result);
        assertEquals("正常消耗不足时余额一个字节都不能变", 5L,
                store.read(7L, ItemType.CURRENCY).get(1).longValue());
    }

    @Test
    public void reclaimMayOverdrawIntoDebt() {
        FakeSource source = new FakeSource();
        SnapshotItemStore store = new SnapshotItemStore(new SnapshotStore<>("user_item", source));
        store.add(7L, ItemType.CURRENCY, 1, 5L);
        UserItemService service = new UserItemService(
                SimpleItemCatalog.of(ItemDefine.unlimited(ItemType.CURRENCY, 1)), store);

        ItemResult result = service.reduce(ItemChangeContext.of(7L, ItemChangeReason.RECLAIM,
                "reclaim-overdraft", List.of(Item.of(ItemType.CURRENCY, 1, 8L)), "gm-alice"));

        assertEquals("追缴必须能扣下去（欠款语义）", ItemResult.SUCCESS, result);
        assertEquals("余额变成负数就是欠款", -3L,
                store.read(7L, ItemType.CURRENCY).get(1).longValue());
    }

    @Test
    public void applyDeltasOverdraftIsExplicit() {
        FakeSource source = new FakeSource();
        SnapshotItemStore store = new SnapshotItemStore(new SnapshotStore<>("user_item", source));
        store.add(7L, ItemType.CURRENCY, 1, 5L);
        Map<ItemType, Map<Integer, Long>> deltas = Map.of(ItemType.CURRENCY, Map.of(1, -8L));

        assertFalse("不允许透支时整批不写", store.applyDeltas(7L, deltas));
        assertEquals(5L, store.read(7L, ItemType.CURRENCY).get(1).longValue());

        assertTrue("显式允许透支才扣成负数", store.applyDeltas(7L, deltas, true));
        assertEquals(-3L, store.read(7L, ItemType.CURRENCY).get(1).longValue());
    }

    /** 内存里的 {@code user_item}：key 是 userId，值是 defineId → amount。 */
    private static final class FakeSource implements SnapshotSource<Long, ItemSnapshot> {

        private final Map<Long, Map<Integer, Long>> db = new ConcurrentHashMap<>();

        private final List<SnapshotEntry<Long, ItemSnapshot>> writes = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public ItemSnapshot load(Long key) {
            Map<Integer, Long> amounts = db.get(key);
            if (amounts == null) {
                return ItemSnapshot.empty();
            }
            ItemSnapshot snapshot = ItemSnapshot.empty();
            for (Map.Entry<Integer, Long> entry : amounts.entrySet()) {
                snapshot = snapshot.withDelta(ItemType.CURRENCY, entry.getKey(), entry.getValue());
            }
            return snapshot;
        }

        @Override
        public void write(List<SnapshotEntry<Long, ItemSnapshot>> entries) {
            for (SnapshotEntry<Long, ItemSnapshot> entry : entries) {
                writes.add(entry);
                db.put(entry.key(), entry.value().amounts(ItemType.CURRENCY));
            }
        }

        @Override
        public Map<String, Object> encode(SnapshotEntry<Long, ItemSnapshot> entry) {
            return Map.of("userId", entry.key(), "state", entry.value().encode());
        }

        @Override
        @SuppressWarnings("unchecked")
        public SnapshotEntry<Long, ItemSnapshot> decode(Map<String, Object> entry) {
            return new SnapshotEntry<>(((Number) entry.get("userId")).longValue(),
                    ItemSnapshot.decode((Map<String, Object>) entry.get("state")));
        }
    }
}
