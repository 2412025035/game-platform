package com.zyd.game.crossserver.room;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.misc.room.core.GameCommand;
import com.zyd.game.misc.room.core.GameContext;
import com.zyd.game.misc.room.core.GameHandler;
import com.zyd.game.misc.room.core.GameView;
import com.zyd.game.misc.room.core.RoomLinks;
import com.zyd.game.misc.room.core.RoomPhase;
import com.zyd.game.misc.room.core.RoomType;
import com.zyd.game.misc.room.core.SettlementOutcome;
import com.zyd.game.misc.room.core.StartResult;
import com.zyd.game.misc.room.plugin.GamePlugin;
import com.zyd.game.misc.room.runtime.DirectRoomExecutor;
import com.zyd.game.misc.room.runtime.RoomManager;
import com.zyd.game.protobuf.support.ProtobufDescriptorPool;
import com.zyd.game.redis.RedisNode;
import com.zyd.game.rpc.match.RoomCalls;
import com.zyd.game.rpc.match.RoomCommandReply;
import com.zyd.game.rpc.match.RoomCreateReply;
import com.zyd.game.rpc.match.RoomCreateRequest;
import com.zyd.game.rpc.match.RoomEnterReply;
import com.zyd.game.rpc.match.RoomEnterRequest;
import com.zyd.game.rpc.match.RoomGameCommandCodec;
import com.zyd.game.rpc.match.RoomGameCommandRequest;
import com.zyd.game.rpc.match.RoomLeaveCodec;
import com.zyd.game.rpc.match.RoomLeaveRequest;
import com.zyd.game.rpc.match.RoomReadyCodec;
import com.zyd.game.rpc.match.RoomReadyRequest;
import com.zyd.game.rpc.match.RoomTicketEnterCodec;
import com.zyd.game.rpc.match.RoomTicketEnterReply;
import com.zyd.game.rpc.match.RoomTicketEnterRequest;
import com.zyd.game.rpc.ticket.RoomTicketStore;

/** 用假插件（2 座 room-test）验证跨服 RoomUnit 完全不依赖具体游戏。 */
public class RoomUnitPluginTest {

    private static final String TYPE_ID = "room-test";
    private static final long EPOCH = 4L;

    @BeforeClass
    public static void loadDescriptors() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && dir != null; depth++) {
            for (Path candidate : List.of(dir.resolve("proto"), dir.resolve("game-platform").resolve("proto"))) {
                if (Files.isDirectory(candidate)) {
                    ProtobufDescriptorPool.instance.loadFiles(candidate.toString());
                    return;
                }
            }
            dir = dir.getParent();
        }
        throw new AssertionError("找不到 proto 目录");
    }

    @Test
    public void createEnterReadyCommandLeaveAndTicketUseOnlyPluginRoomType() {
        FakeGame game = new FakeGame();
        GamePlugin plugin = new GamePlugin() {
            @Override
            public List<RoomType> roomTypes() {
                return List.of(new RoomType(TYPE_ID, "fake-game", 2, 2, 0, Map.of()));
            }

            @Override
            public List<GameHandler> gameHandlers() {
                return List.of(game);
            }

            @Override
            public List<String> pushCommands() {
                return List.of();
            }
        };
        FakeRedis redis = new FakeRedis();
        RoomTicketStore tickets = new RoomTicketStore(redis, () -> 1_700_000_000_000L, () -> "nonce-00000001");
        RoomManager manager = new RoomManager(DirectRoomExecutor.INSTANCE,
                (roomId, type) -> new NoopLinks(), fact -> { }, ownerId -> new RoomUnitTest.ManualTimers(),
                System::currentTimeMillis, new Random(5));
        RoomUnit unit = new RoomUnit(manager, List.of(plugin), EPOCH, tickets, null);
        unit.onLoad();

        assertNotNull(manager.findRoomType(TYPE_ID));
        assertNull("未装斗地主插件就不存在 doudizhu 房型", manager.findRoomType("doudizhu"));

        RoomCreateReply created = unit.create(new RoomCreateRequest("c1", "match-1", TYPE_ID, 100L));
        assertTrue(created.created());
        assertTrue(created.roomId().startsWith(TYPE_ID + "-"));
        String roomId = created.roomId();

        RoomEnterReply owner = unit.enter(new RoomEnterRequest("e1", 100L, 11, roomId, EPOCH));
        RoomEnterReply second = unit.enter(new RoomEnterRequest("e2", 101L, 12, roomId, EPOCH));
        assertTrue(owner.joined());
        assertTrue(second.joined());
        assertEquals(0, owner.seat());
        assertEquals(1, second.seat());

        assertTrue(ready(unit, roomId, 100L).accepted());
        assertTrue(ready(unit, roomId, 101L).accepted());
        assertEquals(RoomPhase.PLAYING, manager.room(roomId).phase());
        assertEquals(1, game.started);

        RoomCommandReply command = gameCommand(unit, roomId, 100L, "3_0", EPOCH);
        assertTrue(command.resultCode(), command.accepted());
        assertEquals(1, game.commands);

        assertTrue(leave(unit, roomId, 101L).accepted());
        assertEquals(1, game.exits);

        RoomCreateReply secondRoom = unit.create(new RoomCreateRequest("c2", "match-2", TYPE_ID, 300L));
        assertTrue(secondRoom.created());
        RoomTicketStore.Issued issued = tickets.issue(301L, secondRoom.roomId(), EPOCH, 60, "");
        RoomTicketEnterReply ticketReply = enterByTicket(unit, issued.ticket().nonce(), 13);
        assertTrue(ticketReply.joined());
        assertEquals("房主占 0 号座，新玩家占 1 号座", 1, ticketReply.seat());
        assertEquals("OK", ticketReply.resultCode());
    }

    private static RoomCommandReply ready(RoomUnit unit, String roomId, long userId) {
        RoomReadyCodec codec = new RoomReadyCodec();
        return (RoomCommandReply) codec.decodeReply(unit.handle(RoomCalls.OPERATION_READY,
                codec.encodeRequest(new Object[] {
                        new RoomReadyRequest("ready:" + userId, roomId, userId, EPOCH)})));
    }

    private static RoomCommandReply leave(RoomUnit unit, String roomId, long userId) {
        RoomLeaveCodec codec = new RoomLeaveCodec();
        return (RoomCommandReply) codec.decodeReply(unit.handle(RoomCalls.OPERATION_LEAVE,
                codec.encodeRequest(new Object[] {
                        new RoomLeaveRequest("leave:" + userId, roomId, userId, EPOCH)})));
    }

    private static RoomCommandReply gameCommand(RoomUnit unit, String roomId, long userId, String cmd,
                                                long leaseEpoch) {
        RoomGameCommandCodec codec = new RoomGameCommandCodec();
        return (RoomCommandReply) codec.decodeReply(unit.handle(RoomCalls.OPERATION_GAME_COMMAND,
                codec.encodeRequest(new Object[] {
                        new RoomGameCommandRequest("cmd:" + userId, userId, roomId, cmd,
                                new byte[] {1, 2, 3}, leaseEpoch)})));
    }

    private static RoomTicketEnterReply enterByTicket(RoomUnit unit, String nonce, int zoneId) {
        RoomTicketEnterCodec codec = new RoomTicketEnterCodec();
        return (RoomTicketEnterReply) codec.decodeReply(unit.handle(RoomCalls.OPERATION_ENTER_BY_TICKET,
                codec.encodeRequest(new Object[] {
                        new RoomTicketEnterRequest("ticket:" + nonce, nonce, zoneId)})));
    }

    private static final class FakeGame implements GameHandler {
        int started;
        int commands;
        int exits;

        @Override
        public String gameType() {
            return "fake-game";
        }

        @Override
        public StartResult onStart(GameContext ctx) {
            started++;
            return StartResult.success();
        }

        @Override
        public void onCommand(GameContext ctx, long userId, GameCommand cmd) {
            commands++;
        }

        @Override
        public void onPlayerExit(GameContext ctx, long userId) {
            exits++;
        }

        @Override
        public void onTimeout(GameContext ctx, String kind) {
        }

        @Override
        public GameView viewFor(GameContext ctx, long userId) {
            return GameView.empty();
        }

        @Override
        public SettlementOutcome settle(GameContext ctx) {
            return SettlementOutcome.none("fake");
        }
    }

    private static final class NoopLinks implements RoomLinks {
        @Override public void send(long userId, String cmd, Object msg) { }
        @Override public void broadcast(String cmd, Object msg) { }
        @Override public void publishState(com.zyd.game.misc.room.core.Room room) { }
        @Override public void publishSettlement(com.zyd.game.misc.room.core.Room room,
                                                SettlementOutcome outcome) { }
        @Override public void publishDismissed(com.zyd.game.misc.room.core.Room room, String reason) { }
        @Override public void publishError(long userId, int resultConst, String message) { }
    }

    private static final class FakeRedis implements RedisNode {
        private final Map<String, String> values = new LinkedHashMap<>();

        @Override public synchronized String setex(String key, String value, int seconds) {
            values.put(key, value);
            return "OK";
        }

        @Override public synchronized String getDel(String key) {
            return values.remove(key);
        }

        @Override public synchronized Long del(String key) {
            return values.remove(key) == null ? 0L : 1L;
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
