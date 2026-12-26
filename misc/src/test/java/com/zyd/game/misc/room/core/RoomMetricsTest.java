package com.zyd.game.misc.room.core;

import com.zyd.game.misc.room.runtime.RoomManager;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@link RoomMetrics} 端口：核心在正确时机报告事件，未装配实现时（NOOP）不影响行为。
 *
 * <p>覆盖设计 §10 的全部框架事件：建房 / 解散 / 开局 / 结算与时长 / 拒绝（按错误码）/
 * 托管激活 / 陈旧计时器丢弃。
 */
public class RoomMetricsTest {

    private static final RoomType TYPE = new RoomType("tap-2p", "tap", 2, 2, 0,
            Map.of(TimeoutKinds.SETTLEMENT, 5_000L, TimeoutKinds.OFFLINE_GRACE, 1_000L,
                    TimeoutKinds.EMPTY_RECLAIM, 10_000L));
    private final Recording metrics = new Recording();
    private final ManualTimers timers = new ManualTimers();
    private long now = 1_000_000L;

    private RoomManager newManager() {
        RoomManager manager = new RoomManager(new SyncExecutor(), (roomId, type) -> new SilentLinks(),
                fact -> {
                }, roomId -> timers, () -> now, new Random(7), metrics);
        manager.registerRoomType(TYPE);
        manager.registerGameHandler(new TapGame());
        return manager;
    }

    private String startedRoom(RoomManager manager) throws Exception {
        String roomId = manager.createRoom(100L, TYPE.typeId());
        manager.join(roomId, 101L).get();
        manager.ready(roomId, 100L).get();
        manager.ready(roomId, 101L).get();
        return roomId;
    }

    @Test
    public void createStartSettleDismissAreAllReported() throws Exception {
        RoomManager manager = newManager();
        String roomId = manager.createRoom(100L, TYPE.typeId());
        assertTrue(metrics.events.contains("room.created:tap-2p"));

        manager.join(roomId, 101L).get();
        manager.ready(roomId, 100L).get();
        manager.ready(roomId, 101L).get();
        assertTrue(metrics.events.contains("game.started:tap-2p"));

        now += 2_500L;
        manager.room(roomId).endRound("test");
        assertTrue("结算要带本局时长", metrics.events.contains("game.settled:tap-2p:2500"));

        manager.close();
        assertTrue(metrics.events.contains("room.dismissed:tap-2p:managerClose"));
    }

    @Test
    public void rejectedCommandIsCountedByResultConst() throws Exception {
        RoomManager manager = newManager();
        String roomId = startedRoom(manager);
        Room room = manager.room(roomId);

        room.ready(999L);  // 不在房间
        room.command(999L, new GameCommand(999L, "tap", null));  // PLAYING 但不在座

        assertTrue(metrics.events.contains("cmd.rejected:" + RoomResultConst.NOT_IN_ROOM));
        assertEquals("两次拒绝各记一次", 2, metrics.events.stream().filter(e -> e.startsWith("cmd.rejected")).count());
    }

    @Test
    public void trusteeAndStaleTimerAreReported() throws Exception {
        RoomManager manager = newManager();
        String roomId = startedRoom(manager);
        Room room = manager.room(roomId);

        manager.offline(101L);
        timers.fireAll();
        assertTrue(metrics.events.contains("trustee.activated:1"));

        long gen = room.timerGeneration();
        room.onTimerFired(gen - 1, "turn");
        assertTrue(metrics.events.contains("timer.stale_dropped"));
    }

    @Test
    public void emptyReclaimDismissalCarriesReason() throws Exception {
        RoomManager manager = newManager();
        String roomId = startedRoom(manager);

        manager.offline(100L);
        manager.offline(101L);
        timers.fireAll();

        assertTrue(metrics.events.contains("room.dismissed:tap-2p:emptyReclaim"));
    }

    static final class Recording implements RoomMetrics {
        final List<String> events = new ArrayList<>();

        @Override
        public void roomCreated(String roomType) {
            events.add("room.created:" + roomType);
        }

        @Override
        public void roomDismissed(String roomType, String reason) {
            events.add("room.dismissed:" + roomType + ":" + reason);
        }

        @Override
        public void gameStarted(String roomType) {
            events.add("game.started:" + roomType);
        }

        @Override
        public void gameSettled(String roomType, long durationMs) {
            events.add("game.settled:" + roomType + ":" + durationMs);
        }

        @Override
        public void cmdRejected(int resultConst) {
            events.add("cmd.rejected:" + resultConst);
        }

        @Override
        public void trusteeActivated(int seats) {
            events.add("trustee.activated:" + seats);
        }

        @Override
        public void timerStaleDropped() {
            events.add("timer.stale_dropped");
        }
    }

    static final class SyncExecutor implements RoomManager.RoomExecutor {
        @Override
        public void submit(String roomId, Runnable task) {
            task.run();
        }
    }

    static final class SilentLinks implements RoomLinks {
        @Override
        public void send(long userId, String cmd, Object msg) {
        }

        @Override
        public void broadcast(String cmd, Object msg) {
        }

        @Override
        public void publishState(Room room) {
        }

        @Override
        public void publishSettlement(Room room, SettlementOutcome outcome) {
        }

        @Override
        public void publishDismissed(Room room, String reason) {
        }

        @Override
        public void publishError(long userId, int resultConst, String message) {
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

    static final class TapGame implements GameHandler {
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
        }

        @Override
        public void onPlayerExit(GameContext ctx, long userId) {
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
            return new SettlementOutcome(Map.of(0, 1L, 1, -1L), 0, "tap", new byte[0]);
        }
    }
}
