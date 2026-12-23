package com.zyd.game.crossserver.match;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.zyd.game.misc.match.MatchIntent;
import com.zyd.game.misc.match.MatchQueueStore;
import com.zyd.game.misc.match.RedisMatchQueueStore;
import com.zyd.game.misc.match.StoredMatchIntent;
import com.zyd.game.rpc.match.MatchCalls;
import com.zyd.game.rpc.match.MatchCancelReply;
import com.zyd.game.rpc.match.MatchCancelRequest;
import com.zyd.game.rpc.match.MatchJoinCodec;
import com.zyd.game.rpc.match.MatchJoinReply;
import com.zyd.game.rpc.match.MatchJoinRequest;

/**
 * {@link DdzMatchUnit} 的匹配裁决：入队、凑 3 人、位置、取消幂等、无存储时拒绝。
 *
 * <p>用内存队列替身（{@link InMemoryQueue}）而不起 Redis：被测的是「裁决 + 出队」，
 * 队列本身的 ZSET 语义由 {@code misc} 的 {@code RedisMatchQueueStoreTest} 覆盖。
 */
public class DdzMatchUnitTest {

    private static final String ROOM = "doudizhu";

    private final InMemoryQueue queue = new InMemoryQueue();

    private final DdzMatchUnit unit = new DdzMatchUnit(queue, 3);

    private static MatchJoinRequest join(long userId, int rating, long at) {
        return new MatchJoinRequest("req-" + userId, userId, 1, ROOM, rating, at);
    }

    @Test
    public void firstPlayerWaitsAtPositionOne() {
        MatchJoinReply reply = unit.join(join(1L, 0, 1000));
        assertTrue(reply.accepted());
        assertEquals(1, reply.position());
        assertEquals("OK", reply.reason());
    }

    @Test
    public void secondPlayerWaitsAtPositionTwo() {
        unit.join(join(1L, 0, 1000));
        MatchJoinReply reply = unit.join(join(2L, 0, 2000));
        assertTrue(reply.accepted());
        assertEquals(2, reply.position());
    }

    @Test
    public void thirdPlayerCompletesTableAndQueueIsEmptied() {
        unit.join(join(1L, 0, 1000));
        unit.join(join(2L, 0, 2000));
        MatchJoinReply reply = unit.join(join(3L, 0, 3000));
        assertTrue(reply.accepted());
        assertEquals(0, reply.position()); // 已入桌
        assertEquals(0, queue.size());      // 一桌被整体移除
    }

    @Test
    public void ratingOutsideWindowDoesNotCompleteTable() {
        unit.join(join(1L, 0, 1000));
        unit.join(join(2L, 0, 2000));
        // 第 3 人与前两人评分跨度超过默认窗口：不凑桌，继续排队。
        MatchJoinReply reply = unit.join(join(3L, 1000, 3000));
        assertTrue(reply.accepted());
        assertTrue(reply.position() > 0); // 仍在排队，没入桌
        assertEquals(3, queue.size());
    }

    @Test
    public void cancelIsIdempotent() {
        unit.join(join(7L, 0, 1000));
        MatchCancelReply first = unit.cancel(new MatchCancelRequest("c-1", 7L, ROOM,
                RedisMatchQueueStore.bucket(0)));
        MatchCancelReply second = unit.cancel(new MatchCancelRequest("c-2", 7L, ROOM,
                RedisMatchQueueStore.bucket(0)));
        assertTrue(first.cancelled());
        assertTrue(second.cancelled()); // 幂等：不在队列里也回成功
        assertEquals(0, queue.size());
    }

    @Test
    public void missingStoreRejectsJoinInsteadOfPretending() {
        DdzMatchUnit noStore = new DdzMatchUnit(null, 3);
        MatchJoinReply reply = noStore.join(join(1L, 0, 1000));
        assertFalse(reply.accepted());
        assertEquals(DdzMatchUnit.REASON_STORE_UNAVAILABLE, reply.reason());
    }

    @Test
    public void missingStoreRejectsCancel() {
        DdzMatchUnit noStore = new DdzMatchUnit(null, 3);
        MatchCancelReply reply = noStore.cancel(new MatchCancelRequest("c", 1L, ROOM, 0));
        assertFalse(reply.cancelled());
        assertEquals(DdzMatchUnit.REASON_STORE_UNAVAILABLE, reply.reason());
    }

    @Test
    public void invalidUserIsRejected() {
        MatchJoinReply reply = unit.join(join(0L, 0, 1000));
        assertFalse(reply.accepted());
        assertEquals(DdzMatchUnit.REASON_INVALID, reply.reason());
    }

    @Test
    public void handleDispatchesJoinOperation() {
        byte[] payload = new MatchJoinCodec().encodeRequest(new Object[] {join(1L, 0, 1000)});
        byte[] reply = unit.handle(MatchCalls.OPERATION_JOIN, payload);
        MatchJoinReply decoded = (MatchJoinReply) new MatchJoinCodec().decodeReply(reply);
        assertTrue(decoded.accepted());
    }

    @Test
    public void handleRejectsUnknownOperation() {
        try {
            unit.handle("match.unknown", new byte[0]);
            org.junit.Assert.fail("未知操作应抛异常");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("match.unknown"));
        }
    }

    /** 内存队列：按入队时间排序，语义与 ZSET 实现一致（足够测裁决）。 */
    private static final class InMemoryQueue implements MatchQueueStore {

        private final List<MatchIntent> intents = new ArrayList<>();

        @Override
        public void enqueue(MatchIntent intent) {
            intents.removeIf(existing -> existing.userId() == intent.userId());
            intents.add(intent);
            intents.sort(java.util.Comparator.comparingLong(MatchIntent::enqueuedAtMs));
        }

        @Override
        public void cancel(String roomType, int ratingBucket, long userId) {
            intents.removeIf(existing -> existing.userId() == userId
                    && existing.roomType().equals(roomType)
                    && RedisMatchQueueStore.bucket(existing.rating()) == ratingBucket);
        }

        @Override
        public List<StoredMatchIntent> snapshot(String roomType, int ratingBucket, int limit) {
            List<StoredMatchIntent> out = new ArrayList<>();
            for (MatchIntent intent : intents) {
                if (out.size() >= limit) {
                    break;
                }
                if (intent.roomType().equals(roomType)
                        && RedisMatchQueueStore.bucket(intent.rating()) == ratingBucket) {
                    out.add(new Stored(intent.userId(), intent.zoneId(), intent.rating(),
                            intent.enqueuedAtMs(), intent.roomType()));
                }
            }
            return out;
        }

        @Override
        public int removeAll(String roomType, int ratingBucket, List<Long> userIds) {
            int before = intents.size();
            intents.removeIf(existing -> userIds.contains(existing.userId())
                    && existing.roomType().equals(roomType)
                    && RedisMatchQueueStore.bucket(existing.rating()) == ratingBucket);
            return before - intents.size();
        }

        int size() {
            return intents.size();
        }

        private record Stored(long userId, int zoneId, int rating, long enqueuedAtMs, String roomType)
                implements StoredMatchIntent {
        }
    }
}
