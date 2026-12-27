package com.zyd.game.misc.storage.snapshot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.storage.TableWritePolicy;
import com.zyd.game.misc.storage.WriteMode;
import com.zyd.game.misc.storage.WriteSemantics;
import com.zyd.game.misc.writebehind.FlushTarget;

/**
 * {@link SnapshotStore}：<b>加载一次、版本 CAS、失败只保留未完成、定向刷、释放与淘汰</b>。
 *
 * <p>最要紧的两条：① 刷库期间发生的更新不能被清掉（否则定时刷必丢更新）；
 * ② 部分失败时只清已完成的 key（否则下一轮会把「已写」当成「没写」再写一次）。
 */
public class SnapshotStoreTest {

    private static final String TABLE = "test_snapshot";

    @Before
    public void setUp() {
        TableWritePolicy.register(TABLE, WriteMode.SNAPSHOT, WriteSemantics.ABSOLUTE, 1_000L, "用例");
    }

    @After
    public void tearDown() {
        TableWritePolicy.resetForTests();
    }

    @Test
    public void loadsOnlyOncePerKey() {
        FakeSource source = new FakeSource();
        source.db.put(7L, Map.of("gold", 10L));
        SnapshotStore<Long, Map<String, Long>> store = new SnapshotStore<>(TABLE, source);

        assertEquals(10L, (long) store.get(7L).get("gold"));
        assertEquals(10L, (long) store.get(7L).get("gold"));
        assertEquals(1, source.loads);
        assertEquals(0, store.pendingCount());
    }

    @Test
    public void updateThenFlushWritesAbsoluteValue() {
        FakeSource source = new FakeSource();
        source.db.put(7L, Map.of("gold", 10L));
        SnapshotStore<Long, Map<String, Long>> store = new SnapshotStore<>(TABLE, source);

        store.update(7L, value -> Map.of("gold", value.getOrDefault("gold", 0L) + 5L));
        assertEquals(1, store.pendingCount());

        FlushTarget.FlushOutcome outcome = store.flush();
        assertEquals(1, outcome.written());
        assertEquals(0, store.pendingCount());
        assertEquals(15L, (long) source.db.get(7L).get("gold"));
    }

    @Test
    public void flushWhereWritesOnlyMatchingKeysAndKeepsOthersDirty() {
        FakeSource source = new FakeSource();
        SnapshotStore<Long, Map<String, Long>> store = new SnapshotStore<>(TABLE, source);
        store.update(1L, value -> Map.of("gold", 1L));
        store.update(2L, value -> Map.of("gold", 2L));
        store.update(3L, value -> Map.of("gold", 3L));

        FlushTarget.FlushOutcome outcome = store.flushWhere(key -> key == 2L);

        assertEquals("只刷属于目标单元的 key", 1, outcome.written());
        assertEquals("其他 key 仍保持脏", 2, store.pendingCount());
        assertTrue(source.db.containsKey(2L));
        assertFalse(source.db.containsKey(1L));
        assertFalse(source.db.containsKey(3L));

        store.flush();
        assertEquals(0, store.pendingCount());
        assertTrue(source.db.containsKey(1L));
        assertTrue(source.db.containsKey(3L));
    }

    @Test
    public void updateDuringFlushKeepsDirty() {
        FakeSource source = new FakeSource();
        SnapshotStore<Long, Map<String, Long>> store = new SnapshotStore<>(TABLE, source);
        store.update(7L, value -> Map.of("gold", 1L));

        source.duringWrite = entry -> store.update(7L,
                value -> Map.of("gold", value.getOrDefault("gold", 0L) + 100L));
        store.flush();
        source.duringWrite = null;

        assertEquals("刷库期间发生的更新必须保持脏", 1, store.pendingCount());
        store.flush();
        assertEquals(0, store.pendingCount());
        assertEquals(101L, (long) source.db.get(7L).get("gold"));
    }

    @Test
    public void partialFailureKeepsOnlyUncompletedDirty() {
        FakeSource source = new FakeSource();
        SnapshotStore<Long, Map<String, Long>> store = new SnapshotStore<>(TABLE, source);
        store.update(1L, value -> Map.of("gold", 1L));
        store.update(2L, value -> Map.of("gold", 2L));

        source.completeOnly = Set.of(1L);
        source.failure = new SnapshotWriteException("第二片失败", Set.of(1L), null);
        try {
            store.flush();
            fail("部分失败必须抛");
        } catch (SnapshotWriteException expected) {
            assertEquals(Set.of(1L), expected.completedKeys());
        }
        assertEquals("只有没写成功的 key 保持脏", 1, store.pendingCount());
        assertTrue(source.db.containsKey(1L));
        assertFalse(source.db.containsKey(2L));

        source.completeOnly = null;
        store.flush();
        assertEquals(0, store.pendingCount());
        assertTrue(source.db.containsKey(2L));
    }

    @Test
    public void flushOwnerWritesOnlyThatKey() {
        FakeSource source = new FakeSource();
        SnapshotStore<Long, Map<String, Long>> store = new SnapshotStore<>(TABLE, source);
        store.update(1L, value -> Map.of("gold", 1L));
        store.update(2L, value -> Map.of("gold", 2L));

        assertTrue(store.flushOwner(1L));
        assertEquals(1, source.writes.size());
        assertEquals(1, store.pendingCount());
        assertEquals(1L, (long) source.db.get(1L).get("gold"));
        assertFalse(source.db.containsKey(2L));
    }

    @Test
    public void releaseFlushesThenEvicts() {
        FakeSource source = new FakeSource();
        SnapshotStore<Long, Map<String, Long>> store = new SnapshotStore<>(TABLE, source);
        store.update(1L, value -> Map.of("gold", 1L));

        assertTrue(store.release(1L));
        assertEquals(0, store.size());
        assertEquals(0, store.pendingCount());
        assertTrue(source.db.containsKey(1L));
    }

    @Test
    public void releaseKeepsDirtyWhenFlushFails() {
        FakeSource source = new FakeSource();
        SnapshotStore<Long, Map<String, Long>> store = new SnapshotStore<>(TABLE, source);
        source.failure = new RuntimeException("库不可用");
        store.update(1L, value -> Map.of("gold", 1L));

        assertFalse(store.release(1L));
        assertEquals("刷失败不能淘汰：淘汰就是丢玩家资产", 1, store.size());
        assertEquals(1, store.pendingCount());
    }

    @Test
    public void evictCleanToKeepsDirty() {
        FakeSource source = new FakeSource();
        SnapshotStore<Long, Map<String, Long>> store = new SnapshotStore<>(TABLE, source);
        store.get(1L);
        store.update(2L, value -> Map.of("gold", 2L));

        assertEquals(1, store.evictCleanTo(0));
        assertEquals(1, store.size());
        assertEquals(1, store.pendingCount());
        assertTrue(source.db.isEmpty());
    }

    @Test
    public void snapshotPendingRoundTrips() {
        FakeSource source = new FakeSource();
        SnapshotStore<Long, Map<String, Long>> store = new SnapshotStore<>(TABLE, source);
        store.update(1L, value -> Map.of("gold", 5L));

        List<Map<String, Object>> snapshot = store.snapshotPending();
        assertEquals(1, snapshot.size());

        SnapshotStore<Long, Map<String, Long>> restored = new SnapshotStore<>(TABLE, source);
        assertEquals(1, restored.restorePending(snapshot));
        assertEquals(1, restored.pendingCount());
        assertEquals(5L, (long) restored.get(1L).get("gold"));
    }

    @Test
    public void concurrentUpdatesDoNotLoseUpdates() throws Exception {
        FakeSource source = new FakeSource();
        SnapshotStore<Long, Map<String, Long>> store = new SnapshotStore<>(TABLE, source);
        int threads = 8;
        int perThread = 200;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        store.update(1L, value -> Map.of("n", value.getOrDefault("n", 0L) + 1L));
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals((long) threads * perThread, (long) store.get(1L).get("n"));
    }

    /** 可注入失败与「写时回调」的替身数据源。 */
    private static final class FakeSource implements SnapshotSource<Long, Map<String, Long>> {

        private final Map<Long, Map<String, Long>> db = new ConcurrentHashMap<>();

        private final List<SnapshotEntry<Long, Map<String, Long>>> writes = new CopyOnWriteArrayList<>();

        private volatile int loads;

        private volatile RuntimeException failure;

        private volatile Set<Long> completeOnly;

        private volatile Consumer<SnapshotEntry<Long, Map<String, Long>>> duringWrite;

        @Override
        public Map<String, Long> load(Long key) {
            loads++;
            return db.getOrDefault(key, Map.of());
        }

        @Override
        public void write(List<SnapshotEntry<Long, Map<String, Long>>> entries) {
            for (SnapshotEntry<Long, Map<String, Long>> entry : entries) {
                Set<Long> only = completeOnly;
                if (only != null && !only.contains(entry.key())) {
                    continue;
                }
                Consumer<SnapshotEntry<Long, Map<String, Long>>> hook = duringWrite;
                if (hook != null) {
                    hook.accept(entry);
                }
                writes.add(entry);
                db.put(entry.key(), entry.value());
            }
            RuntimeException fail = failure;
            if (fail != null) {
                failure = null;
                throw fail;
            }
        }

        @Override
        public Map<String, Object> encode(SnapshotEntry<Long, Map<String, Long>> entry) {
            return Map.of("key", entry.key(), "value", entry.value());
        }

        @Override
        @SuppressWarnings("unchecked")
        public SnapshotEntry<Long, Map<String, Long>> decode(Map<String, Object> entry) {
            return new SnapshotEntry<>(((Number) entry.get("key")).longValue(),
                    (Map<String, Long>) entry.get("value"));
        }
    }
}
