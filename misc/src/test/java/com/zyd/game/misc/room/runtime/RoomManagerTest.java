package com.zyd.game.misc.room.runtime;

import com.zyd.game.misc.room.core.GameCommand;
import com.zyd.game.misc.room.core.GameContext;
import com.zyd.game.misc.room.core.GameHandler;
import com.zyd.game.misc.room.core.GameView;
import com.zyd.game.misc.room.core.JoinResult;
import com.zyd.game.misc.room.core.Room;
import com.zyd.game.misc.room.core.RoomLinks;
import com.zyd.game.misc.room.core.RoomType;
import com.zyd.game.misc.room.core.SettlementOutcome;
import com.zyd.game.misc.room.core.StartResult;
import com.zyd.game.misc.room.core.TimerScheduler;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.Assert.*;

/**
 * {@link RoomManager} 的房间表、索引与串行投递。
 *
 * <p>用同步执行器代替房间 actor：在单线程里断言「操作都被投递并执行」，
 * 不依赖 actor 运行时的启动。
 */
public class RoomManagerTest {

    private static final RoomType TYPE = new RoomType("tap-2p", "tap", 2, 2, 0,
            Map.of("settlement", 5_000L, "offlineGrace", 1_000L));
    private final SyncExecutor executor = new SyncExecutor();
    private final ManualTimers timers = new ManualTimers();
    private final List<String> settlements = new ArrayList<>();

    private RoomManager newManager() {
        RoomManager manager = new RoomManager(executor, (roomId, type) -> new RecordingLinks(),
                fact -> settlements.add(fact.roomId() + ":" + fact.round() + ":" + fact.summary()),
                roomId -> timers, System::currentTimeMillis, new Random(7));
        manager.registerRoomType(TYPE);
        manager.registerGameHandler(new TapGame());
        return manager;
    }

    private RoomManager newManager(String roomIdNamespace) {
        RoomManager manager = new RoomManager(executor, (roomId, type) -> new RecordingLinks(),
                fact -> settlements.add(fact.roomId() + ":" + fact.round() + ":" + fact.summary()),
                roomId -> timers, System::currentTimeMillis, new Random(7), null, roomIdNamespace);
        manager.registerRoomType(TYPE);
        manager.registerGameHandler(new TapGame());
        return manager;
    }

    @Test
    public void createRoomRegistersOwnerAndSeat() {
        RoomManager manager = newManager();
        String roomId = manager.createRoom(100L, TYPE.typeId());
        assertEquals("tap-2p-1", roomId);
        assertEquals(roomId, manager.roomIdOf(100L));
        assertNotNull(manager.room(roomId));
        assertEquals(100L, manager.room(roomId).seatOf(100L).userId());
        assertEquals("tap-2p-2", manager.createRoom(200L, TYPE.typeId()));
    }

    @Test
    public void roomIdNamespaceKeepsIdsUniqueAcrossEpochs() {
        RoomManager epoch1 = newManager("v1-g0-e1");
        RoomManager epoch2 = newManager("v1-g0-e2");

        assertEquals("tap-2p-v1-g0-e1-1", epoch1.createRoom(100L, TYPE.typeId()));
        assertEquals("tap-2p-v1-g0-e2-1", epoch2.createRoom(100L, TYPE.typeId()));
    }

    @Test
    public void joinTracksPlayerIndexAndIsIdempotent() throws Exception {
        RoomManager manager = newManager();
        String roomId = manager.createRoom(100L, TYPE.typeId());
        assertEquals(JoinResult.JOINED, manager.join(roomId, 101L).get());
        assertEquals(roomId, manager.roomIdOf(101L));
        assertEquals(JoinResult.REJOINED, manager.join(roomId, 101L).get());
        assertEquals(JoinResult.ROOM_FULL, manager.join(roomId, 102L).get());
        assertNull(manager.roomIdOf(102L));
    }

    @Test
    public void unknownRoomDoesNotThrowForJoin() throws Exception {
        RoomManager manager = newManager();
        assertEquals(JoinResult.GAME_IN_PROGRESS, manager.join("nope", 100L).get());
        assertFalse(manager.leave("nope", 100L).get());
        assertFalse(manager.ready("nope", 100L).get());
    }

    @Test
    public void operationsAreSubmittedInOrder() throws Exception {
        RoomManager manager = newManager();
        String roomId = manager.createRoom(100L, TYPE.typeId());
        manager.join(roomId, 101L).get();
        manager.ready(roomId, 100L).get();
        manager.ready(roomId, 101L).get();
        assertEquals(List.of(roomId, roomId, roomId), executor.order);
        assertEquals(1, manager.room(roomId).round());
    }

    @Test
    public void leaveClearsPlayerIndex() throws Exception {
        RoomManager manager = newManager();
        String roomId = manager.createRoom(100L, TYPE.typeId());
        manager.join(roomId, 101L).get();
        assertTrue(manager.leave(roomId, 101L).get());
        assertNull(manager.roomIdOf(101L));
    }

    @Test
    public void duplicateRoomTypeOrGameIsRejected() {
        RoomManager manager = newManager();
        try {
            manager.registerRoomType(TYPE);
            fail("重复注册必须失败");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("tap-2p"));
        }
        try {
            manager.registerGameHandler(new TapGame());
            fail("重复注册必须失败");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("tap"));
        }
    }

    @Test
    public void registerPluginRejectsMissingHandlerWithoutPartialRegistration() {
        RoomManager manager = newManager();
        com.zyd.game.misc.room.plugin.GamePlugin broken =
                new com.zyd.game.misc.room.plugin.GamePlugin() {
                    @Override
                    public List<com.zyd.game.misc.room.core.RoomType> roomTypes() {
                        return List.of(new com.zyd.game.misc.room.core.RoomType("broken-type", "missing-handler",
                                2, 2, 0, Map.of()));
                    }

                    @Override
                    public List<GameHandler> gameHandlers() {
                        return List.of();
                    }

                    @Override
                    public List<String> pushCommands() {
                        return List.of();
                    }
                };
        try {
            manager.register(broken);
            fail("房型缺少处理器必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("missing-handler"));
        }
        assertNull("校验失败不能留下半套房型注册", manager.findRoomType("broken-type"));
    }

    @Test
    public void unregisteredTypeOrGameIsRejectedOnCreate() {
        RoomManager manager = newManager();
        try {
            manager.createRoom(100L, "missing");
            fail("未注册类型必须失败");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("missing"));
        }
    }

    @Test
    public void settledRoomIsReportedToSettlementPort() throws Exception {
        RoomManager manager = newManager();
        String roomId = manager.createRoom(100L, TYPE.typeId());
        manager.join(roomId, 101L).get();
        manager.ready(roomId, 100L).get();
        manager.ready(roomId, 101L).get();
        Room room = manager.room(roomId);
        room.command(100L, new GameCommand(100L, "tap", null));
        assertEquals(1, settlements.size());
        assertEquals(roomId + ":1:tap", settlements.get(0));
    }

    @Test
    public void closeDismissesRoomsAndRejectsLaterOperations() {
        RoomManager manager = newManager();
        String roomId = manager.createRoom(100L, TYPE.typeId());
        Room room = manager.room(roomId);
        manager.close();
        assertTrue(room.isDestroyed());
        assertEquals(0, manager.roomCount());
        try {
            manager.createRoom(200L, TYPE.typeId());
            fail("关闭后不能建房");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("已关闭"));
        }
    }

    @Test
    public void rejectedExecutorSurfacesAsFailedFuture() throws Exception {
        RoomManager manager = new RoomManager(new RoomExecutor() {
            @Override
            public <T> CompletableFuture<T> execute(String roomId, Supplier<T> work) {
                throw new RejectedExecutionException("full");
            }
        }, (roomId, type) -> new RecordingLinks(), fact -> {
        }, roomId -> timers, System::currentTimeMillis, new Random(7));
        manager.registerRoomType(TYPE);
        manager.registerGameHandler(new TapGame());
        String roomId = manager.createRoom(100L, TYPE.typeId());

        CompletableFuture<JoinResult> future = manager.join(roomId, 101L);
        assertTrue("执行器拒绝必须显式失败", future.isCompletedExceptionally());
        ExecutionException error = assertThrows(ExecutionException.class, future::get);
        assertTrue(error.getCause().getMessage().contains("房间忙"));
        assertTrue(manager.leave(roomId, 101L).isCompletedExceptionally());
        assertTrue(manager.ready(roomId, 101L).isCompletedExceptionally());
        assertTrue(manager.command(roomId, 101L, new GameCommand(101L, "tap", null)).isCompletedExceptionally());
    }

    @Test
    public void taskFailureIsPropagatedToFuture() throws Exception {
        RoomManager manager = new RoomManager(new RoomExecutor() {
            @Override
            public <T> CompletableFuture<T> execute(String roomId, Supplier<T> work) {
                try {
                    return CompletableFuture.completedFuture(work.get());
                } catch (Throwable e) {
                    return CompletableFuture.failedFuture(e);
                }
            }
        }, (roomId, type) -> new RecordingLinks(), fact -> {
        }, roomId -> timers, System::currentTimeMillis, new Random(7));
        manager.registerRoomType(TYPE);
        manager.registerGameHandler(new TapGame() {
            @Override
            public void onCommand(GameContext ctx, long userId, GameCommand cmd) {
                throw new IllegalStateException("boom");
            }
        });
        String roomId = manager.createRoom(100L, TYPE.typeId());
        manager.join(roomId, 101L).get();
        manager.ready(roomId, 100L).get();
        manager.ready(roomId, 101L).get();
        ExecutionException error = assertThrows(ExecutionException.class,
                () -> manager.command(roomId, 100L, new GameCommand(100L, "tap", null)).get());
        assertTrue(error.getCause() instanceof IllegalStateException);
        assertEquals("boom", error.getCause().getMessage());
    }

    @Test
    public void unknownRoomCommandFailsFuture() {
        RoomManager manager = newManager();
        assertTrue(manager.command("nope", 1L, new GameCommand(1L, "tap", null)).isCompletedExceptionally());
    }

    @Test
    public void createRoomIsThreadSafe() throws Exception {
        RoomManager manager = newManager();
        int threads = 8;
        int perThread = 50;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<List<String>>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                Future<List<String>> f = pool.submit(() -> {
                    List<String> ids = new ArrayList<>(perThread);
                    for (int i = 0; i < perThread; i++) {
                        ids.add(manager.createRoom(Thread.currentThread().getId() * 10_000L + i,
                                TYPE.typeId()));
                    }
                    return ids;
                });
                futures.add(f);
            }
            Set<String> all = new HashSet<>();
            for (Future<List<String>> f : futures) {
                all.addAll(f.get(10, TimeUnit.SECONDS));
            }
            assertEquals(threads * perThread, all.size());
            assertEquals(threads * perThread, manager.roomCount());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void resultConstMapping() {
        assertEquals(0, RoomManager.resultConstOf(JoinResult.JOINED));
        assertEquals(0, RoomManager.resultConstOf(JoinResult.REJOINED));
        assertEquals(com.zyd.game.misc.room.core.RoomResultConst.ROOM_FULL,
                RoomManager.resultConstOf(JoinResult.ROOM_FULL));
        assertEquals(com.zyd.game.misc.room.core.RoomResultConst.GAME_IN_PROGRESS,
                RoomManager.resultConstOf(JoinResult.GAME_IN_PROGRESS));
    }

    @Test
    public void offlineRoutesToOwningRoom() throws Exception {
        RoomManager manager = newManager();
        String roomId = manager.createRoom(100L, TYPE.typeId());
        manager.join(roomId, 101L).get();
        manager.offline(101L);
        assertNull("等待阶段断线释放座位", manager.room(roomId).seatOf(101L));
        manager.offline(999L); // 不在房间：无副作用
    }

    @Test
    public void voteNextRoundForwardsToRoom() throws Exception {
        RoomManager manager = newManager();
        String roomId = manager.createRoom(100L, TYPE.typeId());
        manager.join(roomId, 101L).get();
        manager.ready(roomId, 100L).get();
        manager.ready(roomId, 101L).get();
        Room room = manager.room(roomId);
        room.command(100L, new GameCommand(100L, "tap", null));
        assertEquals(com.zyd.game.misc.room.core.RoomPhase.SETTLEMENT, room.phase());
        manager.voteNextRound(roomId, 100L);
        manager.voteNextRound(roomId, 101L);
        assertEquals(2, room.round());
        assertEquals(com.zyd.game.misc.room.core.RoomPhase.PLAYING, room.phase());
    }

    @Test
    public void offlineInWaitingClearsPlayerIndex() throws Exception {
        RoomManager manager = newManager();
        String roomId = manager.createRoom(100L, TYPE.typeId());
        manager.join(roomId, 101L).get();
        manager.offline(101L);
        assertNull("等待阶段断线释放座位后必须清掉玩家索引", manager.roomIdOf(101L));
        assertNull(manager.room(roomId).seatOf(101L));
    }

    @Test
    public void leaveDuringPlayKeepsPlayerIndexUntilSeatReleased() throws Exception {
        RoomManager manager = newManager();
        String roomId = manager.createRoom(100L, TYPE.typeId());
        manager.join(roomId, 101L).get();
        manager.ready(roomId, 100L).get();
        manager.ready(roomId, 101L).get();
        assertTrue(manager.leave(roomId, 101L).get());
        assertEquals("对局中离开只交给插件，座位仍占着，索引保留", roomId, manager.roomIdOf(101L));
    }

    @Test
    public void trusteeSeatReleasedAtRoundEndClearsPlayerIndex() throws Exception {
        RoomManager manager = newManager();
        String roomId = manager.createRoom(100L, TYPE.typeId());
        manager.join(roomId, 101L).get();
        manager.ready(roomId, 100L).get();
        manager.ready(roomId, 101L).get();
        manager.offline(101L);
        timers.fireAll();  // 宽限到期 → TRUSTEE
        assertEquals(com.zyd.game.misc.room.core.SeatState.TRUSTEE,
                manager.room(roomId).seatOf(101L).state());

        manager.command(roomId, 100L, new GameCommand(100L, "tap", null)).get();  // 立即结算

        assertNull("托管座位局末释放后索引清掉", manager.roomIdOf(101L));
        assertEquals(1, manager.room(roomId).seatedCount());
    }

    @Test
    public void allOfflineReclaimDismissesRoomAndClearsTables() throws Exception {
        RoomManager manager = newManager();
        String roomId = manager.createRoom(100L, TYPE.typeId());
        manager.join(roomId, 101L).get();
        manager.ready(roomId, 100L).get();
        manager.ready(roomId, 101L).get();
        manager.offline(100L);
        manager.offline(101L);
        assertNotNull("回收前房间仍在表里", manager.room(roomId));

        timers.fireAll();  // 宽限 → 托管 → 空房回收解散

        assertNull("回收后摘表", manager.room(roomId));
        assertNull(manager.roomIdOf(100L));
        assertNull(manager.roomIdOf(101L));
        assertEquals(0, manager.roomCount());
    }

    // ------------------------------------------------------------ 空闲回收与玩家索引

    static final class SyncExecutor implements RoomExecutor {
        final List<String> order = new ArrayList<>();

        @Override
        public <T> CompletableFuture<T> execute(String roomId, Supplier<T> work) {
            order.add(roomId);
            try {
                return CompletableFuture.completedFuture(work.get());
            } catch (Throwable e) {
                return CompletableFuture.failedFuture(e);
            }
        }
    }

    static final class RecordingLinks implements RoomLinks {
        final List<String> events = new ArrayList<>();

        @Override
        public void send(long userId, String cmd, Object msg) {
            events.add("send:" + userId + ":" + cmd);
        }

        @Override
        public void broadcast(String cmd, Object msg) {
            events.add("broadcast:" + cmd);
        }

        @Override
        public void publishState(Room room) {
            events.add("state:" + room.roomId() + ":" + room.phase());
        }

        @Override
        public void publishSettlement(Room room, SettlementOutcome outcome) {
            events.add("settle:" + room.roomId() + ":" + outcome.summary());
        }

        @Override
        public void publishDismissed(Room room, String reason) {
            events.add("dismissed:" + room.roomId() + ":" + reason);
        }

        @Override
        public void publishError(long userId, int resultConst, String message) {
            events.add("error:" + userId + ":" + resultConst);
        }
    }

    /**
     * 两人一局、点一下就得分的假游戏。
     */
    static class TapGame implements GameHandler {
        @Override
        public String gameType() {
            return "tap";
        }

        @Override
        public StartResult onStart(GameContext ctx) {
            return StartResult.success();
        }

        @Override
        public void onCommand(GameContext ctx, long userId, GameCommand cmd) {
            ctx.endRound();
        }

        @Override
        public void onPlayerExit(GameContext ctx, long userId) {
        }

        @Override
        public void onTimeout(GameContext ctx, String kind) {
        }

        @Override
        public Optional<GameCommand> trusteeMove(GameContext ctx, long userId) {
            return Optional.empty();
        }

        @Override
        public GameView viewFor(GameContext ctx, long userId) {
            return GameView.empty();
        }

        @Override
        public SettlementOutcome settle(GameContext ctx) {
            return new SettlementOutcome(Map.of(0, 1L), 0, "tap", new byte[0]);
        }
    }

    static final class ManualTimers implements TimerScheduler {
        final List<Runnable> pending = new ArrayList<>();

        @Override
        public TimerHandle scheduleOnce(long delayMillis, Runnable task) {
            pending.add(task);
            return () -> pending.remove(task);
        }

        void fireAll() {
            List<Runnable> snapshot = new ArrayList<>(pending);
            pending.clear();
            snapshot.forEach(Runnable::run);
        }
    }
}
