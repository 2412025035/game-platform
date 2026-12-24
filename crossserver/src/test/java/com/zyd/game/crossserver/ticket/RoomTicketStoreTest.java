package com.zyd.game.crossserver.ticket;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.protobuf.support.ProtobufDescriptorPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool;

/**
 * {@link RoomTicket} 与 {@link RoomTicketStore}：签发 → 消费 → 重放被拒、
 * 并发消费只有一个赢家、过期与伪造分别拒绝、Redis 不可用不是业务拒绝。
 */
public class RoomTicketStoreTest {

    @BeforeClass
    public static void loadProtoDescriptors() {
        // 描述符池是整体替换：必须一次性把仓库全部 .ds 载入，否则其它协议的用例会失去描述符。
        // user.dir 在 Maven 下是模块目录（crossserver/），在 IDE 下可能是仓库根，向上找一次。
        java.nio.file.Path root = java.nio.file.Path.of("").toAbsolutePath().normalize();
        if (!java.nio.file.Files.isDirectory(root.resolve("proto")) && root.getParent() != null) {
            root = root.getParent();
        }
        String protoDir = root.resolve("proto").toString();
        ProtobufDescriptorPool.instance.loadFiles(protoDir);
        ProtobufMappingPool.instance.loadFiles(protoDir);
        assertNotNull("room_ticket.ds 必须已生成（见 proto/README.md 的生成链）",
                ProtobufDescriptorPool.instance.getDescriptor(RoomTicket.MESSAGE_NAME));
    }

    private static FakeRedis redis;
    private static long now = 1_700_000_000_000L;
    private static String nonce = "nonce-00000001";
    private static RoomTicketStore store;

    @org.junit.Before
    public void setUp() {
        redis = new FakeRedis();
        now = 1_700_000_000_000L;
        nonce = "nonce-00000001";
        store = new RoomTicketStore(redis, () -> now, () -> nonce);
    }

    @Test
    public void issueThenConsumeThenReplayIsRejected() {
        RoomTicketStore.Issued issued = store.issue(101L, "room-1", 7L, 60, "rating=1200");
        assertEquals(60, issued.ttlSeconds());
        assertEquals(issued.ticket().key(), redis.keys().iterator().next());
        assertEquals(60, redis.ttls().get(issued.ticket().key()).intValue());

        RoomTicketStore.Consumption first = store.consume(issued.ticket().nonce());
        assertTrue("第一次消费必须成功", first.accepted());
        assertEquals(101L, first.ticket().userId());
        assertEquals("room-1", first.ticket().roomId());
        assertEquals(7L, first.ticket().leaseEpoch());
        assertEquals("rating=1200", first.ticket().ratingDigest());
        assertTrue("GETDEL 必须已经删掉键", redis.keys().isEmpty());

        RoomTicketStore.Consumption replay = store.consume(issued.ticket().nonce());
        assertFalse("同一张票第二次必须被拒", replay.accepted());
        assertEquals(TicketRejectReason.REPLAYED, replay.rejectReason());
    }

    @Test
    public void protobufRoundTripKeepsAllFields() {
        RoomTicket ticket = new RoomTicket(101L, "room-1", 7L, 1_700_000_060_000L,
                "nonce-abcdefgh", "rating=1200");
        RoomTicket decoded = RoomTicket.decode(ticket.encode());
        assertEquals(ticket, decoded);
        assertEquals(ticket.key(), decoded.key());
    }

    @Test
    public void concurrentConsumptionHasExactlyOneWinner() throws Exception {
        RoomTicketStore.Issued issued = store.issueWithNonce(101L, "room-1", 7L, 60, "", "nonce-concurrent1");
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<RoomTicketStore.Consumption>> tasks = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                tasks.add(() -> store.consume(issued.ticket().nonce()));
            }
            List<Future<RoomTicketStore.Consumption>> futures = pool.invokeAll(tasks);
            int accepted = 0;
            for (Future<RoomTicketStore.Consumption> future : futures) {
                RoomTicketStore.Consumption result = future.get();
                if (result.accepted()) {
                    accepted++;
                } else {
                    assertEquals(TicketRejectReason.REPLAYED, result.rejectReason());
                }
            }
            assertEquals("并发消费只能有一个赢家", 1, accepted);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void expiredTicketIsRejectedEvenBeforeRedisTtlDeletesIt() {
        RoomTicketStore.Issued issued = store.issue(101L, "room-1", 7L, 60, "");
        now += 60_001L; // Redis 还没惰性删除（假 Redis 不会按时间删），但业务时间已过期

        RoomTicketStore.Consumption result = store.consume(issued.ticket().nonce());
        assertEquals(TicketRejectReason.EXPIRED, result.rejectReason());
        assertTrue("过期票已被 GETDEL 取走，不会留在 Redis 里", redis.keys().isEmpty());
    }

    @Test
    public void corruptedPayloadIsRejectedAsBadTicket() {
        store.issue(101L, "room-1", 7L, 60, "");
        redis.values.put("roomticket:nonce-00000001", "not-base64!!!");

        assertEquals(TicketRejectReason.BAD_TICKET, store.consume("nonce-00000001").rejectReason());
    }

    @Test
    public void mismatchedNonceInsidePayloadIsRejected() {
        RoomTicket other = new RoomTicket(101L, "room-1", 7L, now + 60_000L, "nonce-99999999", "");
        redis.values.put("roomticket:nonce-00000001",
                java.util.Base64.getEncoder().encodeToString(other.encode()));

        assertEquals("键与内容不一致说明键被污染或有人伪造", TicketRejectReason.BAD_TICKET,
                store.consume("nonce-00000001").rejectReason());
    }

    @Test
    public void redisFailureIsUnavailableNotReplayed() {
        store.issue(101L, "room-1", 7L, 60, "");
        redis.failGetDel = true;

        RoomTicketStore.Consumption result = store.consume("nonce-00000001");
        assertEquals("Redis 不可达是部署故障，绝不能折成「重放」或「业务拒绝」",
                TicketRejectReason.UNAVAILABLE, result.rejectReason());
    }

    @Test
    public void revokeRemovesUnconsumedTicket() {
        RoomTicketStore.Issued issued = store.issue(101L, "room-1", 7L, 60, "");
        store.revoke(issued.ticket().nonce());

        assertEquals(TicketRejectReason.REPLAYED, store.consume(issued.ticket().nonce()).rejectReason());
    }

    @Test
    public void matchesChecksIdentityWithoutChangingOneTimeSemantics() {
        RoomTicket ticket = new RoomTicket(101L, "room-1", 7L, now + 60_000L, "nonce-abcdefgh", "");
        assertTrue(RoomTicketStore.matches(ticket, 101L, "room-1", 7L));
        assertFalse(RoomTicketStore.matches(ticket, 102L, "room-1", 7L));
        assertFalse(RoomTicketStore.matches(ticket, 101L, "room-1", 8L));
    }

    @Test
    public void invalidTicketFieldsAreRejectedAtConstruction() {
        org.junit.Assert.assertThrows(IllegalArgumentException.class,
                () -> new RoomTicket(0L, "room-1", 7L, now + 1000L, "nonce-abcdefgh", ""));
        org.junit.Assert.assertThrows(IllegalArgumentException.class,
                () -> new RoomTicket(101L, "room:1", 7L, now + 1000L, "nonce-abcdefgh", ""));
        org.junit.Assert.assertThrows(IllegalArgumentException.class,
                () -> new RoomTicket(101L, "room-1", 7L, now + 1000L, "short", ""));
    }

    /** 内存假 Redis：getDel 是原子的（synchronized），其余命令只记下键与 TTL。 */
    private static final class FakeRedis implements com.zyd.game.redis.RedisNode {
        private final Map<String, String> values = new HashMap<>();
        private final Map<String, Integer> ttls = new HashMap<>();
        private boolean failGetDel;

        @Override
        public synchronized String setex(String key, String value, int seconds) {
            values.put(key, value);
            ttls.put(key, seconds);
            return "OK";
        }

        @Override
        public synchronized String getDel(String key) {
            if (failGetDel) {
                throw new IllegalStateException("redis down");
            }
            return values.remove(key);
        }

        @Override
        public synchronized Long del(String key) {
            return values.remove(key) == null ? 0L : 1L;
        }

        java.util.Set<String> keys() {
            return values.keySet();
        }

        java.util.Map<String, Integer> ttls() {
            return ttls;
        }

        @Override public String get(String key) { return values.get(key); }
        @Override public String set(String key, String value) { values.put(key, value); return "OK"; }
        @Override public boolean compareAndSet(String key, String expected, String newValue, int ttlSeconds) {
            throw new UnsupportedOperationException();
        }
        @Override public boolean compareAndDeleteBoth(String primaryKey, String secondaryKey, String expected) {
            throw new UnsupportedOperationException();
        }
        @Override public Long incr(String key) { throw new UnsupportedOperationException(); }
        @Override public Long expire(String key, int seconds) { throw new UnsupportedOperationException(); }
        @Override public String mset(Map<String, String> keyValues) { throw new UnsupportedOperationException(); }
        @Override public void close() { }
    }
}
