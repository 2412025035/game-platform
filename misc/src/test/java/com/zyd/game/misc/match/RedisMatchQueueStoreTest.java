package com.zyd.game.misc.match;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.redis.RedisNode;

/** Redis 匹配队列：用内存 ZSET 替身验证编码、去重、取消、快照与移除。 */
public class RedisMatchQueueStoreTest {

    /** 只实现匹配队列用到的三个 ZSET 方法的内存替身。 */
    private static final class FakeZNode implements RedisNode {
        final Map<String, Map<String, Double>> sorted = new LinkedHashMap<>();

        @Override
        public String get(String key) { throw new UnsupportedOperationException(); }
        @Override
        public String set(String key, String value) { throw new UnsupportedOperationException(); }
        @Override
        public String setex(String key, String value, int seconds) { throw new UnsupportedOperationException(); }
        @Override
        public String getDel(String key) { throw new UnsupportedOperationException(); }
        @Override
        public boolean compareAndSet(String key, String expected, String newValue, int ttlSeconds) {
            throw new UnsupportedOperationException();
        }
        @Override
        public boolean compareAndDeleteBoth(String primaryKey, String secondaryKey, String expected) {
            throw new UnsupportedOperationException();
        }
        @Override
        public Long del(String key) { throw new UnsupportedOperationException(); }
        @Override
        public Long incr(String key) { throw new UnsupportedOperationException(); }
        @Override
        public Long expire(String key, int seconds) { throw new UnsupportedOperationException(); }
        @Override
        public String mset(Map<String, String> keyValues) { throw new UnsupportedOperationException(); }
        @Override
        public void close() { }

        @Override
        public Long zadd(String key, double score, String member) {
            Map<String, Double> set = sorted.computeIfAbsent(key, k -> new LinkedHashMap<>());
            set.put(member, score);
            return 1L;
        }

        @Override
        public List<String> zrange(String key, int start, int stop) {
            Map<String, Double> set = sorted.get(key);
            if (set == null) {
                return List.of();
            }
            List<Map.Entry<String, Double>> entries = new ArrayList<>(set.entrySet());
            entries.sort((a, b) -> {
                int byScore = Double.compare(a.getValue(), b.getValue());
                return byScore != 0 ? byScore : a.getKey().compareTo(b.getKey());
            });
            int from = Math.max(0, start);
            int to = stop < 0 ? entries.size() - 1 : Math.min(entries.size() - 1, stop);
            List<String> out = new ArrayList<>();
            for (int i = from; i <= to; i++) {
                out.add(entries.get(i).getKey());
            }
            return out;
        }

        @Override
        public Long zrem(String key, String... members) {
            Map<String, Double> set = sorted.get(key);
            if (set == null) {
                return 0L;
            }
            long removed = 0;
            for (String m : members) {
                if (set.remove(m) != null) {
                    removed++;
                }
            }
            return removed;
        }
    }

    private record Intent(long userId, int zoneId, String roomType, int rating, long enqueuedAtMs)
            implements MatchIntent {
    }

    private static Intent intent(long userId, int zoneId, int rating, long seq) {
        return new Intent(userId, zoneId, "doudizhu", rating, seq);
    }

    @Test
    public void enqueueAndSnapshotPreserveOrder() {
        FakeZNode node = new FakeZNode();
        RedisMatchQueueStore queue = new RedisMatchQueueStore(node);
        queue.enqueue(intent(1, 1, 0, 30));
        queue.enqueue(intent(2, 2, 0, 10));
        queue.enqueue(intent(3, 3, 0, 20));

        List<StoredMatchIntent> snapshot = queue.snapshot("doudizhu", 0, 10);
        assertEquals("按入队时间（score）升序", List.of(2L, 3L, 1L),
                snapshot.stream().map(StoredMatchIntent::userId).toList());
        assertEquals(2, snapshot.get(0).zoneId());
    }

    @Test
    public void encodeDecodeRoundTrip() {
        Intent i = intent(7, 9, 0, 20);
        String encoded = RedisMatchQueueStore.encode(i);
        StoredMatchIntent decoded = RedisMatchQueueStore.decode(encoded);
        org.junit.Assert.assertNotNull("编码 " + encoded + " 必须能解码", decoded);
        assertEquals(7L, decoded.userId());
        assertEquals(9, decoded.zoneId());
        assertEquals("doudizhu", decoded.roomType());
    }

    @Test
    public void reenqueueReplacesOldIntent() {
        FakeZNode node = new FakeZNode();
        RedisMatchQueueStore queue = new RedisMatchQueueStore(node);
        queue.enqueue(intent(7, 1, 0, 10));
        org.junit.Assert.assertEquals("第一次入队后应有 1 条", 1,
                queue.snapshot("doudizhu", 0, 10).size());
        queue.enqueue(intent(7, 9, 0, 20)); // 换区服重新入队

        List<StoredMatchIntent> snapshot = queue.snapshot("doudizhu", 0, 10);
        assertEquals("同一玩家只保留一条", 1, snapshot.size());
        assertEquals(9, snapshot.get(0).zoneId());
    }

    @Test
    public void cancelRemovesOnlyTargetUser() {
        FakeZNode node = new FakeZNode();
        RedisMatchQueueStore queue = new RedisMatchQueueStore(node);
        queue.enqueue(intent(1, 1, 0, 1));
        queue.enqueue(intent(2, 2, 0, 2));
        queue.cancel("doudizhu", 0, 1);

        assertEquals(List.of(2L), queue.snapshot("doudizhu", 0, 10).stream()
                .map(StoredMatchIntent::userId).toList());
        queue.cancel("doudizhu", 0, 1); // 幂等
        assertEquals(1, queue.snapshot("doudizhu", 0, 10).size());
    }

    @Test
    public void removeAllTakesWholeTable() {
        FakeZNode node = new FakeZNode();
        RedisMatchQueueStore queue = new RedisMatchQueueStore(node);
        queue.enqueue(intent(1, 1, 0, 1));
        queue.enqueue(intent(2, 2, 0, 2));
        queue.enqueue(intent(3, 3, 0, 3));
        queue.enqueue(intent(4, 4, 0, 4));

        assertEquals(3, queue.removeAll("doudizhu", 0, List.of(1L, 2L, 3L)));
        assertEquals(List.of(4L), queue.snapshot("doudizhu", 0, 10).stream()
                .map(StoredMatchIntent::userId).toList());
    }

    @Test
    public void ratingBucketSeparatesQueues() {
        assertTrue(RedisMatchQueueStore.bucket(299) == 0);
        assertTrue(RedisMatchQueueStore.bucket(300) == 1);
        assertTrue(RedisMatchQueueStore.bucket(-1) == -1);
        assertEquals("match:doudizhu:1", RedisMatchQueueStore.key("doudizhu", 1));
    }

    @Test
    public void dirtyMemberIsSkipped() {
        FakeZNode node = new FakeZNode();
        node.zadd("match:doudizhu:0", 1.0, "garbage");
        RedisMatchQueueStore queue = new RedisMatchQueueStore(node);
        assertTrue(queue.snapshot("doudizhu", 0, 10).isEmpty());
    }
}
