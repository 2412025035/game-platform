package com.zyd.game.loginserver.session;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

import com.zyd.game.loginserver.testsupport.FakeRedisNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Redis 会话存储的语义：签发 → 查询 → 撤销 → 过期，以及「同一用户只保留一个会话」。
 *
 * <p>用内存 Redis 而不是真实例：这些断言全部是键与值的语义，与网络无关；
 * 真实例的连通性由部署探针负责。
 */
class RedisSessionStoreTest {

    private static final int TTL = 60;

    private final FakeRedisNode redis = new FakeRedisNode();
    private final Clock clock = Clock.fixed(Instant.ofEpochMilli(1_000_000L), ZoneOffset.UTC);
    private final SessionTokens tokens = new SessionTokens();
    private final RedisSessionStore store = new RedisSessionStore(redis, tokens, clock, TTL);

    @Test
    void issueWritesSiAndTokenKeysWithTtl() {
        String token = store.issue(new SessionRecord(7, 100, "127.0.0.1", 3, 0));

        assertEquals(token, redis.get("si_7"), "游戏服读的会话键必须指向这个 token");
        assertTrue(redis.has("st_" + token), "token 索引必须存在");
        assertEquals(TTL, redis.ttl("si_7"), "会话键的有效期");
        assertEquals(TTL, redis.ttl("st_" + token), "索引的有效期");
    }

    @Test
    void findReturnsTheRecord() {
        String token = store.issue(new SessionRecord(7, 100, "127.0.0.1", 3, 0));

        SessionRecord record = store.find(token).orElseThrow();
        assertEquals(7, record.userId());
        assertEquals(100, record.accountId());
        assertEquals(3, record.zoneId());
        assertEquals("127.0.0.1", record.ip());
        assertEquals(1_000_000L, record.createTimeMs(), "签发时刻来自注入的时钟");
        assertTrue(store.find("no-such-token").isEmpty());
    }

    @Test
    void issuingAgainInvalidatesPreviousSession() {
        String first = store.issue(new SessionRecord(7, 100, "127.0.0.1", 3, 0));
        String second = store.issue(new SessionRecord(7, 100, "10.0.0.2", 4, 0));

        assertFalse(first.equals(second));
        assertTrue(store.find(first).isEmpty(), "旧会话必须失效（防会话固定）");
        assertTrue(store.find(second).isPresent());
        assertEquals(second, redis.get("si_7"));
    }

    @Test
    void revokeRemovesTokenAndSessionKey() {
        String token = store.issue(new SessionRecord(7, 100, "127.0.0.1", 3, 0));

        assertTrue(store.revoke(token));
        assertTrue(store.find(token).isEmpty());
        assertFalse(redis.has("si_7"), "撤销后游戏服也不应该再认这个会话");
        assertFalse(store.revoke(token), "重复撤销返回 false");
    }

    @Test
    void revokeDoesNotDeleteNewerSession() {
        String old = store.issue(new SessionRecord(7, 100, "127.0.0.1", 3, 0));
        String current = store.issue(new SessionRecord(7, 100, "127.0.0.1", 3, 0));

        store.revoke(old);

        assertEquals(current, redis.get("si_7"), "撤销旧 token 不能删掉用户的新会话");
        assertTrue(store.find(current).isPresent());
    }

    @Test
    void sessionExpiresWithStorageTtl() {
        String token = store.issue(new SessionRecord(7, 100, "127.0.0.1", 3, 0));

        redis.advanceSeconds(TTL);

        assertTrue(store.find(token).isEmpty(), "过期由存储 TTL 强制，不看客户端时间戳");
    }

    @Test
    void failedCompareAndSwitchDoesNotDeleteWinner() {
        String winner = store.issue(new SessionRecord(7, 100, "127.0.0.1", 3, 0));
        class CompetingRedis extends FakeRedisNode {
            private boolean firstCompare = true;

            @Override
            public synchronized boolean compareAndSet(String key, String expected, String newValue, int ttl) {
                if (firstCompare) {
                    firstCompare = false;
                    // 模拟另一个实例在 GET 之后抢先轮换。
                    setex("st_winner-token", "winner-fact", ttl);
                    super.compareAndSet(key, expected, "winner-token", ttl);
                    return false;
                }
                return super.compareAndSet(key, expected, newValue, ttl);
            }
        }
        FakeRedisNode competing = new CompetingRedis();
        RedisSessionStore concurrent = new RedisSessionStore(competing, tokens, clock, TTL);
        assertThrows(RedisSessionStore.ConcurrentSessionRotationException.class,
                () -> concurrent.issue(new SessionRecord(7, 100, "127.0.0.1", 3, 0)));
        assertEquals("winner-token", competing.get("si_7"));
        assertTrue(competing.has("st_winner-token"));
        assertEquals(winner, redis.get("si_7"));
    }

    @Test
    void ttlMustBePositive() {
        try {
            new RedisSessionStore(redis, new SessionTokens(), clock, 0);
            throw new AssertionError("0 秒有效期必须被拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("有效期"));
        }
    }
}
