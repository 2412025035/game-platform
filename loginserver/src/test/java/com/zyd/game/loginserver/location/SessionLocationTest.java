package com.zyd.game.loginserver.location;

import org.junit.jupiter.api.Test;

import com.zyd.game.loginserver.testsupport.FakeRedisNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 位置格式与写入：<b>逐字节</b>对齐游戏服的解析口径。
 *
 * <p>这是「跨进程数据格式」的守卫：格式错了不会报错，只会让别的进程读到 null。
 */
class SessionLocationTest {

    @Test
    void redisValueIsZoneUnitZoneHostPort() {
        assertEquals("12_34_10.0.0.1:7000", new SessionLocation(12, 34, "10.0.0.1:7000").redisValue());
    }

    @Test
    void rejectsMalformedInput() {
        assertThrows(() -> new SessionLocation(0, 1, "h:1"));
        assertThrows(() -> new SessionLocation(1, 0, "h:1"));
        assertThrows(() -> new SessionLocation(1, 1, "no-port"));
        assertThrows(() -> new SessionLocation(1, 1, ":7000"));
        assertThrows(() -> new SessionLocation(1, 1, null));
    }

    @Test
    void writerSetsBothLocationKeysToSameValue() {
        FakeRedisNode redis = new FakeRedisNode();
        new SessionLocationWriter(redis).write(7, new SessionLocation(12, 34, "10.0.0.1:7000"));

        assertEquals("12_34_10.0.0.1:7000", redis.get("sloc_7"));
        assertEquals(redis.get("sloc_7"), redis.get("sploc_7"), "两个键的值必须相同");
    }

    @Test
    void clearRemovesCurrentLocationOnly() {
        FakeRedisNode redis = new FakeRedisNode();
        SessionLocationWriter writer = new SessionLocationWriter(redis);
        writer.write(7, new SessionLocation(12, 34, "10.0.0.1:7000"));

        writer.clear(7);

        assertFalse(redis.has("sloc_7"));
        assertTrue(redis.has("sploc_7"), "上一次位置保留（换机判定要读它）");
    }

    private static void assertThrows(Runnable action) {
        try {
            action.run();
            throw new AssertionError("应当抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }
}
