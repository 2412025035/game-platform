package com.zyd.game.gm.crossserver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.zyd.game.redis.RedisNode;

/**
 * 读取适配器只做三件事：SCAN 用 {@code match:*} 前缀、ZCARD 缺值按 0、ZRANGE 按 limit 取头部。
 * 用最小 RedisNode 替身验证命令参数，不起 Redis。
 */
class RedisCrossServerQueueReaderTest {

    private static class StubNode implements RedisNode {

        String scannedPattern;

        int scannedLimit;

        String zcardKey;

        String zrangeKey;

        int zrangeStart;

        int zrangeStop;

        Long zcardResult = 0L;

        List<String> zrangeResult = List.of();

        List<String> scanResult = List.of();

        @Override
        public List<String> scanKeys(String pattern, int limit) {
            scannedPattern = pattern;
            scannedLimit = limit;
            return scanResult;
        }

        @Override
        public Long zcard(String key) {
            zcardKey = key;
            return zcardResult;
        }

        @Override
        public List<String> zrange(String key, int start, int stop) {
            zrangeKey = key;
            zrangeStart = start;
            zrangeStop = stop;
            return zrangeResult;
        }

        @Override
        public String get(String key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String set(String key, String value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String setex(String key, String value, int seconds) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getDel(String key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean compareAndSet(String key, String expected, String newValue, int ttlSeconds) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean compareAndDeleteBoth(String primaryKey, String secondaryKey, String expected) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Long del(String key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Long incr(String key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Long expire(String key, int seconds) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String mset(Map<String, String> keyValues) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
            throw new UnsupportedOperationException();
        }
    }

    @Test
    void readerShouldUseScanZcardAndHeadRangeOnly() {
        StubNode node = new StubNode();
        node.scanResult = List.of("match:g0:doudizhu:0");
        node.zcardResult = 3L;
        node.zrangeResult = List.of("a", "b");
        RedisCrossServerQueueReader reader = new RedisCrossServerQueueReader(node);

        assertEquals(List.of("match:g0:doudizhu:0"), reader.scanQueueKeys(50));
        assertEquals("match:*", node.scannedPattern);
        assertEquals(50, node.scannedLimit);

        assertEquals(3L, reader.queueSize("match:g0:doudizhu:0"));
        assertEquals("match:g0:doudizhu:0", node.zcardKey);

        assertEquals(List.of("a", "b"), reader.members("match:g0:doudizhu:0", 2));
        assertEquals("match:g0:doudizhu:0", node.zrangeKey);
        assertEquals(0, node.zrangeStart);
        assertEquals(1, node.zrangeStop);
    }

    @Test
    void readerShouldTolerateNullResultsFromRedisNode() {
        StubNode node = new StubNode() {
            @Override
            public List<String> scanKeys(String pattern, int limit) {
                return null;
            }

            @Override
            public Long zcard(String key) {
                return null;
            }

            @Override
            public List<String> zrange(String key, int start, int stop) {
                return null;
            }
        };
        RedisCrossServerQueueReader reader = new RedisCrossServerQueueReader(node);

        assertTrue(reader.scanQueueKeys(10).isEmpty());
        assertEquals(0L, reader.queueSize("match:g0:doudizhu:0"));
        assertTrue(reader.members("match:g0:doudizhu:0", 10).isEmpty());
        assertTrue(reader.members("match:g0:doudizhu:0", 0).isEmpty());
    }
}
