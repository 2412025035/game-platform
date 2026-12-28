package com.zyd.game.crossserver.room;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.zyd.game.crossserver.CrossActorDispatcher;
import com.zyd.game.crossserver.FeatureLifecycleType;
import com.zyd.game.crossserver.GameServerGateway;
import com.zyd.game.crossserver.WarZoneUnitContext;
import com.zyd.game.rpc.match.RoomCalls;
import com.zyd.game.rpc.match.RoomCreateCodec;
import com.zyd.game.rpc.match.RoomCreateReply;
import com.zyd.game.rpc.match.RoomCreateRequest;
import com.zyd.game.rpc.match.RoomEnterCodec;
import com.zyd.game.rpc.match.RoomEnterReply;
import com.zyd.game.rpc.match.RoomEnterRequest;

/**
 * <b>真实分片 Actor 下的 {@link RoomUnit}</b>：验证「Actor 线程内不自锁」与「外部线程并发进房由 Actor 串行化」。
 *
 * <p>同步执行器会把这两件事全部掩盖：在 Actor 线程里再次向同一 Actor 调 {@code call().join()}
 * 在同步执行器下是直接递归执行（看不出问题），在真进程里会卡到 RPC 超时。这里用
 * {@link RoomUnit#RoomUnit(WarZoneUnitContext, com.zyd.game.rpc.ticket.RoomTicketStore,
 * CrossServerMetrics)} 生产装配起真 Actor。
 */
public class RoomUnitActorRuntimeTest {

    private static final String PURPOSE = "actor_room_test";
    private static final long EPOCH = 1L;
    private static final CrossActorDispatcher DISPATCHER = new CrossActorDispatcher(PURPOSE);

    private static byte[] createRequest(String matchId, String roomType, long owner) {
        return new RoomCreateCodec().encodeRequest(new Object[] {
                new RoomCreateRequest("req-create-" + matchId, matchId, roomType, owner)});
    }

    private static RoomCreateReply create(byte[] payload) {
        return (RoomCreateReply) new RoomCreateCodec().decodeReply(payload);
    }

    private static byte[] enterRequest(String requestId, long userId, int zoneId, String roomId) {
        return new RoomEnterCodec().encodeRequest(new Object[] {
                new RoomEnterRequest(requestId, userId, zoneId, roomId, EPOCH)});
    }

    private static RoomEnterReply enter(byte[] payload) {
        return (RoomEnterReply) new RoomEnterCodec().decodeReply(payload);
    }

    private static RoomUnit unit() {
        WarZoneUnitContext context = new WarZoneUnitContext(PURPOSE, 1L, 0, List.of(11), EPOCH,
                FeatureLifecycleType.PERSISTENT, GameServerGateway.noop());
        RoomUnit unit = new RoomUnit(context, null, null);
        unit.onLoad();
        return unit;
    }

    @Test
    public void handleOnShardActorThreadShouldNotSelfDeadlock() throws Exception {
        RoomUnit unit = unit();
        ExecutorService runner = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "test-on-actor");
            thread.setDaemon(true);
            return thread;
        });
        try {
            Future<RoomEnterReply> future = runner.submit(() -> DISPATCHER.call(DISPATCHER.shardActor(0), () -> {
                // 生产上宿主就是把 handle 投到分片 Actor 上执行的：这里必须能内联完成，
                // 否则 manager.join 会向同一个 Actor 再投并 join —— 自己等自己。
                RoomCreateReply created = create(unit.handle(RoomCalls.OPERATION_CREATE,
                        createRequest("m-on-actor", "doudizhu", 100L)));
                assertTrue("在 Actor 上下文里建房必须成功", created.created());
                return enter(unit.handle(RoomCalls.OPERATION_ENTER,
                        enterRequest("r-on-actor", 100L, 3, created.roomId())));
            }));
            RoomEnterReply reply = future.get(10, TimeUnit.SECONDS);
            assertTrue("Actor 线程内 handle 进房必须成功", reply.joined());
            assertEquals(0, reply.seat());
        } finally {
            runner.shutdownNow();
        }
    }

    @Test
    public void concurrentExternalHandlesShouldBeSerialisedByShardActor() throws Exception {
        RoomUnit unit = unit();
        RoomCreateReply created = create(unit.handle(RoomCalls.OPERATION_CREATE,
                createRequest("m-concurrent", "doudizhu", 100L)));
        assertTrue(created.created());
        String roomId = created.roomId();

        int players = 8;
        ExecutorService pool = Executors.newFixedThreadPool(players);
        CyclicBarrier start = new CyclicBarrier(players);
        List<Future<RoomEnterReply>> futures = new ArrayList<>();
        Set<Integer> joinedSeats = ConcurrentHashMap.newKeySet();
        try {
            for (int i = 0; i < players; i++) {
                long userId = 200L + i;
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    // 生产宿主就是把整次 handle 投到分片 Actor 上执行（而不是在 RPC 线程里直接调）：
                    // 很多 + join 都在同一条 Actor 线程上串行。
                    return DISPATCHER.call(DISPATCHER.shardActor(0),
                            () -> enter(unit.handle(RoomCalls.OPERATION_ENTER,
                                    enterRequest("r-" + userId, userId, 11, roomId))));
                }));
            }
            int joined = 0;
            for (Future<RoomEnterReply> future : futures) {
                RoomEnterReply reply = future.get(10, TimeUnit.SECONDS);
                if (reply.joined()) {
                    joined++;
                    assertTrue("座位不能重复分配：" + reply.seat(), joinedSeats.add(reply.seat()));
                } else {
                    assertEquals("房主已占 0 号座，只剩 1/2 两个座位", "ROOM_FULL", reply.resultCode());
                }
            }
            assertFalse(joinedSeats.contains(0));
            assertEquals("斗地主 3 人房：房主 1 人 + 并发进来的 2 人", 2, joined);
            assertEquals(Set.of(1, 2), joinedSeats);
        } finally {
            pool.shutdownNow();
        }
    }
}
