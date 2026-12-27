package com.zyd.game.misc.match;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.redis.RedisNode;

/** Redis 匹配队列：用内存 ZSET 替身验证编码、去重、取消、快照、原子领取与作用域隔离。 */
public class RedisMatchQueueStoreTest {

    /** 实现匹配队列用到的 ZSET 与原子原语的内存替身（语义与 Lua 脚本一致）。 */
    private static final class FakeZNode implements RedisNode {
        final Map<String, Map<String, Double>> sorted = new LinkedHashMap<>();
        final Map<String, Integer> ttls = new LinkedHashMap<>();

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

        @Override
        public boolean zremIfAllPresent(String key, String... members) {
            Map<String, Double> set = sorted.get(key);
            if (set == null || members == null || members.length == 0) {
                return false;
            }
            for (String m : members) {
                if (!set.containsKey(m)) {
                    return false;
                }
            }
            for (String m : members) {
                set.remove(m);
            }
            return true;
        }

        @Override
        public Long zremByPrefix(String key, String prefix) {
            Map<String, Double> set = sorted.get(key);
            if (set == null) {
                return 0L;
            }
            List<String> doomed = new ArrayList<>();
            for (String m : set.keySet()) {
                if (m.startsWith(prefix)) {
                    doomed.add(m);
                }
            }
            doomed.forEach(set::remove);
            return (long) doomed.size();
        }

        @Override
        public Long zaddReplacingPrefix(String key, String prefix, double score, String member, int ttlSeconds) {
            zremByPrefix(key, prefix);
            zadd(key, score, member);
            if (ttlSeconds > 0) {
                ttls.put(key, ttlSeconds);
            }
            return 1L;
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
        queue.enqueue("", intent(1, 1, 0, 30));
        queue.enqueue("", intent(2, 2, 0, 10));
        queue.enqueue("", intent(3, 3, 0, 20));

        List<StoredMatchIntent> snapshot = queue.snapshot("", "doudizhu", 0, 10);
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
        queue.enqueue("", intent(7, 1, 0, 10));
        assertEquals("第一次入队后应有 1 条", 1,
                queue.snapshot("", "doudizhu", 0, 10).size());
        queue.enqueue("", intent(7, 9, 0, 20)); // 换区服重新入队

        List<StoredMatchIntent> snapshot = queue.snapshot("", "doudizhu", 0, 10);
        assertEquals("同一玩家只保留一条", 1, snapshot.size());
        assertEquals(9, snapshot.get(0).zoneId());
    }

    @Test
    public void prefixDedupeDoesNotTouchOtherUsersWithSamePrefixStart() {
        FakeZNode node = new FakeZNode();
        RedisMatchQueueStore queue = new RedisMatchQueueStore(node);
        queue.enqueue("", intent(1, 1, 0, 1));
        queue.enqueue("", intent(10, 1, 0, 2)); // userId=10 不能被 userId=1 的前缀 1| 误删

        assertEquals(2, queue.snapshot("", "doudizhu", 0, 10).size());
    }

    @Test
    public void cancelRemovesOnlyTargetUser() {
        FakeZNode node = new FakeZNode();
        RedisMatchQueueStore queue = new RedisMatchQueueStore(node);
        queue.enqueue("", intent(1, 1, 0, 1));
        queue.enqueue("", intent(2, 2, 0, 2));
        queue.cancel("", "doudizhu", 0, 1);

        assertEquals(List.of(2L), queue.snapshot("", "doudizhu", 0, 10).stream()
                .map(StoredMatchIntent::userId).toList());
        queue.cancel("", "doudizhu", 0, 1); // 幂等
        assertEquals(1, queue.snapshot("", "doudizhu", 0, 10).size());
    }

    @Test
    public void claimRemovesWholeTableOnlyWhenEveryoneIsStillQueued() {
        FakeZNode node = new FakeZNode();
        RedisMatchQueueStore queue = new RedisMatchQueueStore(node);
        queue.enqueue("", intent(1, 1, 0, 1));
        queue.enqueue("", intent(2, 2, 0, 2));
        queue.enqueue("", intent(3, 3, 0, 3));
        queue.enqueue("", intent(4, 4, 0, 4));
        List<StoredMatchIntent> snapshot = queue.snapshot("", "doudizhu", 0, 10);
        List<StoredMatchIntent> table = snapshot.subList(0, 3);

        // 先由另一裁决者拿走桌内一名成员，再领取整桌：原子领取必须整体失败且一个都不删
        assertTrue(queue.claim("", "doudizhu", 0, snapshot.subList(0, 1)));
        assertFalse("成员不全时不得删任何人", queue.claim("", "doudizhu", 0, table));
        assertEquals("失败领取不能删掉任何成员", 3, queue.snapshot("", "doudizhu", 0, 10).size());

        // 剩下的 3 人仍可被原子领取
        assertTrue(queue.claim("", "doudizhu", 0, snapshot.subList(1, 4)));
        assertEquals(0, queue.snapshot("", "doudizhu", 0, 10).size());
        assertFalse("已经领走的桌不能再领", queue.claim("", "doudizhu", 0, snapshot.subList(1, 4)));
    }

    @Test
    public void enqueueRefreshesKeyTtl() {
        FakeZNode node = new FakeZNode();
        RedisMatchQueueStore queue = new RedisMatchQueueStore(node);
        queue.enqueue("g0", intent(1, 1, 0, 1));
        assertEquals(Integer.valueOf(RedisMatchQueueStore.QUEUE_TTL_SECONDS),
                node.ttls.get("match:g0:doudizhu:0"));
    }

    @Test
    public void scopeIsolatesQueuesByGroup() {
        FakeZNode node = new FakeZNode();
        RedisMatchQueueStore queue = new RedisMatchQueueStore(node);
        queue.enqueue("g0", intent(1, 1, 0, 1));
        queue.enqueue("g1", intent(2, 2, 0, 2));

        assertEquals("g0 只看见本组", List.of(1L), queue.snapshot("g0", "doudizhu", 0, 10).stream()
                .map(StoredMatchIntent::userId).toList());
        assertEquals("g1 只看见本组", List.of(2L), queue.snapshot("g1", "doudizhu", 0, 10).stream()
                .map(StoredMatchIntent::userId).toList());
        assertEquals("不分组口径读不到分组的队列", 0, queue.snapshot("", "doudizhu", 0, 10).size());
    }

    @Test
    public void ratingBucketSeparatesQueues() {
        assertTrue(RedisMatchQueueStore.bucket(299) == 0);
        assertTrue(RedisMatchQueueStore.bucket(300) == 1);
        assertTrue(RedisMatchQueueStore.bucket(-1) == -1);
        assertEquals("match:doudizhu:1", RedisMatchQueueStore.key("doudizhu", 1));
        assertEquals("match:g0:doudizhu:1", RedisMatchQueueStore.key("g0", "doudizhu", 1));
    }

    @Test
    public void dirtyMemberIsSkipped() {
        FakeZNode node = new FakeZNode();
        node.zadd("match:doudizhu:0", 1.0, "garbage");
        RedisMatchQueueStore queue = new RedisMatchQueueStore(node);
        assertTrue(queue.snapshot("", "doudizhu", 0, 10).isEmpty());
    }
}
