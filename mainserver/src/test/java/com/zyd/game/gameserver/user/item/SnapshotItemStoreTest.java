package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.item.ItemType;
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
    public void readOfUnknownUserIsEmpty() {
        FakeSource source = new FakeSource();
        SnapshotItemStore store = new SnapshotItemStore(new SnapshotStore<>("user_item", source));
        assertTrue(store.read(404L, ItemType.CURRENCY).isEmpty());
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
