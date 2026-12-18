package com.zyd.game.misc.room.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.Test;

/**
 * {@link Room} 的状态机、座位、计时器代数与重连语义。
 *
 * <h2>为什么这些必须有用例</h2>
 * 它们的失效表现都是「线上偶发、日志正常」：非法阶段迁移悄悄生效、陈旧定时器把
 * 别人的回合判超时、重连者的手牌被别人看到。这里用假时钟、手动计时器和记录型
 * 出口，把这些行为钉死。
 */
public class RoomTest {

    // ------------------------------------------------------------ 测试替身

    /** 手动计时器：用例自己决定什么时候触发。 */
    static final class ManualTimers implements TimerScheduler {
        final List<Task> tasks = new ArrayList<>();

        static final class Task implements TimerHandle {
            final long delay;
            final Runnable runnable;
            boolean cancelled;

            Task(long delay, Runnable runnable) {
                this.delay = delay;
                this.runnable = runnable;
            }

            @Override
            public void cancel() {
                cancelled = true;
            }
        }

        @Override
        public TimerHandle scheduleOnce(long delayMillis, Runnable task) {
            Task t = new Task(delayMillis, task);
            tasks.add(t);
            return t;
        }

        /** 触发最后一个未取消的任务。 */
        void fireLatest() {
            for (int i = tasks.size() - 1; i >= 0; i--) {
                Task t = tasks.get(i);
                if (!t.cancelled) {
                    t.cancelled = true;
                    t.runnable.run();
                    return;
                }
            }
            fail("没有可触发的计时器");
        }

        int activeCount() {
            int n = 0;
            for (Task t : tasks) {
                if (!t.cancelled) {
                    n++;
                }
            }
            return n;
        }
    }

    /** 记录型出口。 */
    static final class RecordingLinks implements RoomLinks {
        final List<String> events = new ArrayList<>();
        final List<String> errors = new ArrayList<>();

        @Override
        public void send(long userId, String cmd, Object msg) {
            events.add("send:" + userId + ":" + cmd + ":" + msg);
        }

        @Override
        public void broadcast(String cmd, Object msg) {
            events.add("broadcast:" + cmd + ":" + msg);
        }

        @Override
        public void publishState(Room room) {
            events.add("state:" + room.phase() + ":" + room.stateVersion());
        }

        @Override
        public void publishSettlement(Room room, SettlementOutcome outcome) {
            events.add("settlement:" + outcome.summary());
        }

        @Override
        public void publishDismissed(Room room, String reason) {
            events.add("dismissed:" + reason);
        }

        @Override
        public void publishError(long userId, int resultConst, String message) {
            errors.add(userId + ":" + resultConst + ":" + message);
        }
    }

    /** 极简插件：记录回调，视图里把「手牌」只发给本人。 */
    static final class FakeGame implements GameHandler {
        final List<String> calls = new ArrayList<>();
        boolean startOk = true;
        int timeoutCount;

        @Override
        public String gameType() {
            return "fake";
        }

        @Override
        public StartResult onStart(GameContext ctx) {
            calls.add("start:round=" + ctx.round());
            return startOk ? StartResult.success() : StartResult.fail("nope");
        }

        @Override
        public void onCommand(GameContext ctx, long userId, GameCommand cmd) {
            calls.add("command:" + userId + ":" + cmd.cmd());
        }

        @Override
        public void onPlayerOffline(GameContext ctx, long userId) {
            calls.add("offline:" + userId);
        }

        @Override
        public void onPlayerOnline(GameContext ctx, long userId) {
            calls.add("online:" + userId);
        }

        @Override
        public void onPlayerExit(GameContext ctx, long userId) {
            calls.add("exit:" + userId);
        }

        @Override
        public void onTimeout(GameContext ctx, String kind) {
            timeoutCount++;
            calls.add("timeout:" + kind);
        }

        @Override
        public Optional<GameCommand> trusteeMove(GameContext ctx, long userId) {
            return Optional.of(new GameCommand(userId, "trustee", null));
        }

        @Override
        public GameView viewFor(GameContext ctx, long userId) {
            // 手牌只给本人：座位 0 的私有内容不进入别人的视图。
            Seat seat = ctx.seatOf(userId);
            String payload = seat.index() == 0 ? "private-" + userId : "public";
            return new GameView(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }

        @Override
        public SettlementOutcome settle(GameContext ctx) {
            calls.add("settle");
            return new SettlementOutcome(Map.of(0, 3L, 1, -3L), 0, "fake-settle", new byte[] {1});
        }
    }

    private static final RoomType TYPE =
            new RoomType("fake-type", "fake", 3, 3, 2, Map.of(TimeoutKinds.SETTLEMENT, 5_000L,
                    TimeoutKinds.OFFLINE_GRACE, 1_000L, "turn", 2_000L));

    private final ManualTimers timers = new ManualTimers();
    private final RecordingLinks links = new RecordingLinks();
    private final FakeGame game = new FakeGame();
    private long now = 1_000_000L;

    private Room newRoom(long owner) {
        return Room.create("r-1", TYPE, game, links, timers, () -> now, new java.util.Random(42),
                owner);
    }

    /** 坐满三人并全部准备，返回处于 PLAYING 的房间。 */
    private Room playingRoom() {
        Room room = newRoom(100L);
        assertEquals(JoinResult.JOINED, room.join(101L));
        assertEquals(JoinResult.JOINED, room.join(102L));
        assertTrue(room.ready(100L));
        assertTrue(room.ready(101L));
        assertTrue(room.ready(102L));
        assertEquals(RoomPhase.PLAYING, room.phase());
        return room;
    }

    // ------------------------------------------------------------ 座位与加入

    @Test
    public void ownerOccupiesSeatZeroAndJoinFillsNextSeats() {
        Room room = newRoom(100L);
        assertEquals(1, room.seatedCount());
        assertEquals(0, room.seatOf(100L).index());

        assertEquals(JoinResult.JOINED, room.join(101L));
        assertEquals(1, room.seatOf(101L).index());
        assertEquals(JoinResult.JOINED, room.join(102L));
        assertEquals(2, room.seatOf(102L).index());
        assertEquals(JoinResult.ROOM_FULL, room.join(103L));
    }

    @Test
    public void joinIsIdempotentForExistingPlayer() {
        Room room = newRoom(100L);
        assertEquals(JoinResult.REJOINED, room.join(100L));
        assertEquals(1, room.seatedCount());
    }

    @Test
    public void cannotJoinWhilePlaying() {
        Room room = playingRoom();
        assertEquals(JoinResult.GAME_IN_PROGRESS, room.join(103L));
    }

    @Test
    public void readyTogglesAndOnlyAllowedInWaiting() {
        Room room = newRoom(100L);
        assertTrue(room.ready(100L));
        assertEquals(SeatState.READY, room.seatOf(100L).state());
        assertTrue(room.ready(100L));
        assertEquals(SeatState.OCCUPIED, room.seatOf(100L).state());

        Room playing = playingRoom();
        assertFalse(playing.ready(100L));
        assertTrue(links.errors.stream().anyMatch(e -> e.startsWith("100:" + RoomResultConst.ILLEGAL_PHASE)));
    }

    @Test
    public void startRequiresFullHouseAndEveryoneReady() {
        Room room = newRoom(100L);
        room.join(101L);
        room.join(102L);
        assertTrue(room.ready(100L));
        assertTrue(room.ready(101L));
        assertEquals("还有一人没准备，不能开局", RoomPhase.WAITING, room.phase());
        assertTrue(room.ready(102L));
        assertEquals(RoomPhase.PLAYING, room.phase());
        assertEquals(1, room.round());
        assertTrue(game.calls.contains("start:round=1"));
    }

    @Test
    public void startFailureReturnsToWaiting() {
        Room room = newRoom(100L);
        room.join(101L);
        room.join(102L);
        game.startOk = false;
        room.ready(100L);
        room.ready(101L);
        room.ready(102L);
        assertEquals(RoomPhase.WAITING, room.phase());
        assertEquals(1, room.round());
    }

    // ------------------------------------------------------------ 状态机守卫

    @Test
    public void illegalTransitionIsRejectedAndDoesNotChangeState() {
        Room room = newRoom(100L);
        assertFalse(room.transition(RoomPhase.PLAYING, RoomPhase.SETTLEMENT));
        assertEquals(RoomPhase.WAITING, room.phase());
        assertTrue(room.transition(RoomPhase.WAITING, RoomPhase.DISMISSED));
        assertEquals(RoomPhase.DISMISSED, room.phase());
    }

    @Test
    public void commandOnlyAcceptedWhilePlaying() {
        Room room = newRoom(100L);
        room.command(100L, new GameCommand(100L, "3_1", null));
        assertTrue("非对局阶段的命令必须被拒", game.calls.stream().noneMatch(c -> c.startsWith("command")));
        assertTrue(links.errors.stream().anyMatch(e -> e.contains(String.valueOf(RoomResultConst.ILLEGAL_PHASE))));

        Room playing = playingRoom();
        playing.command(100L, new GameCommand(100L, "3_1", null));
        assertTrue(game.calls.contains("command:100:3_1"));
    }

    // ------------------------------------------------------------ 计时器代数

    @Test
    public void staleTimerIsDroppedAfterRearm() {
        Room room = playingRoom();
        long before = room.timerGeneration();
        room.endRound("test");
        assertEquals(RoomPhase.SETTLEMENT, room.phase());
        long gen = room.timerGeneration();
        assertTrue(gen > before);

        // 陈旧的代数是 gen - 1：必须被丢弃，不调用插件。
        int timeoutBefore = game.timeoutCount;
        room.onTimerFired(gen - 1, TimeoutKinds.SETTLEMENT);
        assertEquals("陈旧定时器不能触发插件", timeoutBefore, game.timeoutCount);

        // 当前代数：触发结算超时 → 因为还没打完两局，回到 STARTING/PLAYING。
        timers.fireLatest();
        assertTrue(game.timeoutCount >= timeoutBefore);
    }

    @Test
    public void settlementTimeoutStartsNextRoundUntilMatchLimit() {
        Room room = playingRoom();
        room.endRound("first");
        assertEquals(RoomPhase.SETTLEMENT, room.phase());
        timers.fireLatest();
        assertEquals("未到最大局数，应开下一局", RoomPhase.PLAYING, room.phase());
        assertEquals(2, room.round());

        room.endRound("second");
        timers.fireLatest();
        assertEquals("达到最大局数，回等待", RoomPhase.WAITING, room.phase());
    }

    @Test
    public void nextRoundVoteRequiresAllSeatedPlayers() {
        Room room = playingRoom();
        room.endRound("x");
        room.voteNextRound(100L);
        assertEquals(RoomPhase.SETTLEMENT, room.phase());
        room.voteNextRound(101L);
        assertEquals(RoomPhase.SETTLEMENT, room.phase());
        room.voteNextRound(102L);
        assertEquals(RoomPhase.PLAYING, room.phase());
        assertEquals(2, room.round());
    }

    // ------------------------------------------------------------ 断线与重连

    @Test
    public void offlineDuringGameKeepsSeatAndReconnectRestores() {
        Room room = playingRoom();
        now += 500L;
        room.offline(101L);
        assertEquals(SeatState.OFFLINE, room.seatOf(101L).state());
        assertEquals("对局中不释放座位", 3, room.seatedCount());
        assertTrue(game.calls.contains("offline:101"));
        assertTrue("应有离线宽限计时器", room.deadlineMs() > 0);

        assertEquals(JoinResult.REJOINED, room.join(101L));
        assertEquals(SeatState.OCCUPIED, room.seatOf(101L).state());
        assertTrue(game.calls.contains("online:101"));
    }

    @Test
    public void offlineGraceMarksTrustee() {
        Room room = playingRoom();
        room.offline(101L);
        timers.fireLatest();
        assertEquals(SeatState.TRUSTEE, room.seatOf(101L).state());
    }

    @Test
    public void offlineInWaitingReleasesSeat() {
        Room room = newRoom(100L);
        room.join(101L);
        room.offline(101L);
        assertNull(room.seatOf(101L));
        assertEquals(1, room.seatedCount());
    }

    @Test
    public void lastPlayerLeavingDismissesRoom() {
        Room room = newRoom(100L);
        assertTrue(room.leave(100L));
        assertTrue(room.isDestroyed());
        assertTrue(links.events.stream().anyMatch(e -> e.startsWith("dismissed:empty")));
    }

    @Test
    public void leaveDuringGameIsDelegatedToHandler() {
        Room room = playingRoom();
        assertTrue(room.leave(101L));
        assertTrue(game.calls.contains("exit:101"));
        assertEquals("插件决定是否真正释放座位", 3, room.seatedCount());
    }

    // ------------------------------------------------------------ 观察者投影

    @Test
    public void viewIsPrivatePerObserver() {
        Room room = playingRoom();
        String seat0 = new String(room.viewFor(100L).payload());
        String seat1 = new String(room.viewFor(101L).payload());
        assertEquals("private-100", seat0);
        assertEquals("public", seat1);
        assertFalse("别人的视图不能包含我的手牌", seat1.contains("private-100"));
    }

    @Test
    public void nonSeatedObserverGetsEmptyView() {
        Room room = newRoom(100L);
        assertTrue(room.viewFor(999L).sameAs(GameView.empty()));
    }

    @Test
    public void destroyedRoomRejectsOperations() {
        Room room = newRoom(100L);
        room.dismiss("test");
        try {
            room.join(101L);
            fail("解散后的房间不能再加入");
        } catch (IllegalStateException expected) {
            assertEquals("房间已解散: r-1", expected.getMessage());
        }
    }
}
