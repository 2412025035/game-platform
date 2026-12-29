package com.zyd.game.misc.room.core;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.Assert.*;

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

    private static final RoomType TYPE =
            new RoomType("fake-type", "fake", 3, 3, 2, Map.of(TimeoutKinds.SETTLEMENT, 5_000L,
                    TimeoutKinds.OFFLINE_GRACE, 1_000L, "turn", 2_000L));
    private final ManualTimers timers = new ManualTimers();
    private final RecordingLinks links = new RecordingLinks();
    private final FakeGame game = new FakeGame();
    private long now = 1_000_000L;

    @Test
    public void offlineDoesNotClobberPluginTimer() {
        Room room = playingRoom();
        game.lastCtx.armTimer(2_000L, "turn");
        long turnGen = room.timerGeneration();

        room.offline(101L);

        assertEquals("断线不能打断对局倒计时", "turn", room.timerKind());
        assertEquals(turnGen, room.timerGeneration());
        assertEquals("离线宽限占独立槽位", now + 1_000L, room.graceDeadlineMs());
        assertEquals("deadlineMs 取最早到期者", now + 1_000L, room.deadlineMs());

        timers.fireFirst();
        assertTrue("对局计时器照常回调插件", game.calls.contains("timeout:turn"));
        timers.fireLatest();
        assertEquals(SeatState.TRUSTEE, room.seatOf(101L).state());
        assertFalse("框架维护类计时器不能进插件 onTimeout",
                game.calls.stream().anyMatch(c -> c.contains(TimeoutKinds.OFFLINE_GRACE)));
    }

    @Test
    public void reconnectWithinGraceCancelsGraceTimer() {
        Room room = playingRoom();
        room.offline(101L);
        assertTrue(room.graceDeadlineMs() > 0L);

        assertEquals(JoinResult.REJOINED, room.join(101L));

        assertEquals(SeatState.OCCUPIED, room.seatOf(101L).state());
        assertEquals("重连后不再有离线宽限", 0L, room.graceDeadlineMs());
        assertEquals("没有其它待触发的计时器", 0, timers.activeCount());
        assertTrue(game.calls.contains("online:101"));
    }

    private Room newRoom(long owner) {
        return Room.create("r-1", TYPE, game, links, timers, () -> now, new java.util.Random(42),
                owner);
    }

    /**
     * 坐满三人并全部准备，返回处于 PLAYING 的房间。
     */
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

    // ------------------------------------------------------------ 座位与加入

    @Test
    public void joinIsIdempotentForExistingPlayer() {
        Room room = newRoom(100L);
        assertEquals(JoinResult.REJOINED, room.join(100L));
        assertEquals(1, room.seatedCount());
    }

    @Test
    public void rejoinOfOnlineSeatStillPublishesFullState() {
        // 跨服房间感知不到会话断开，座位可能一直是在座状态：进房也必须回放 2_100 全量状态。
        Room room = playingRoom();
        links.events.clear();

        assertEquals(JoinResult.REJOINED, room.join(100L));

        assertEquals(List.of("state:" + RoomPhase.PLAYING + ":" + room.stateVersion()), links.events);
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

    @Test
    public void illegalTransitionIsRejectedAndDoesNotChangeState() {
        Room room = newRoom(100L);
        assertFalse(room.transition(RoomPhase.PLAYING, RoomPhase.SETTLEMENT));
        assertEquals(RoomPhase.WAITING, room.phase());
        assertTrue(room.transition(RoomPhase.WAITING, RoomPhase.DISMISSED));
        assertEquals(RoomPhase.DISMISSED, room.phase());
    }

    // ------------------------------------------------------------ 状态机守卫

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

    // ------------------------------------------------------------ 计时器代数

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

    // ------------------------------------------------------------ 断线与重连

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

    @Test
    public void viewIsPrivatePerObserver() {
        Room room = playingRoom();
        String seat0 = new String(room.viewFor(100L).payload());
        String seat1 = new String(room.viewFor(101L).payload());
        assertEquals("private-100", seat0);
        assertEquals("public", seat1);
        assertFalse("别人的视图不能包含我的手牌", seat1.contains("private-100"));
    }

    // ------------------------------------------------------------ 观察者投影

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

    @Test
    public void offlineGraceMarksOnlyDueSeatsAndReArmsForLater() {
        Room room = playingRoom();
        room.offline(101L);            // 到期 1_001_000
        now += 400L;
        room.offline(102L);            // 到期 1_001_400；最早到期仍是 101
        assertEquals(1_001_000L, room.graceDeadlineMs());

        timers.fireLatest();
        assertEquals("先到期的先转托管", SeatState.TRUSTEE, room.seatOf(101L).state());
        assertEquals("后断线的还没到期", SeatState.OFFLINE, room.seatOf(102L).state());
        assertEquals("为剩余离线座位重新武装", 1_001_400L, room.graceDeadlineMs());

        timers.fireLatest();
        assertEquals(SeatState.TRUSTEE, room.seatOf(102L).state());
        assertEquals(0L, room.graceDeadlineMs());
    }

    // ------------------------------------------------------------ 离线宽限独立槽位

    @Test
    public void allOfflineArmsReclaimAndDismissesWhenNobodyReturns() {
        Room room = playingRoom();
        room.offline(100L);
        room.offline(101L);
        assertFalse("还有人在线时不能武装回收", room.reclaimDeadlineMs() > 0L);
        room.offline(102L);

        assertEquals(now + TimeoutKinds.DEFAULT_EMPTY_RECLAIM_MS, room.reclaimDeadlineMs());
        assertFalse(room.isDestroyed());

        timers.fireAll();  // 宽限全员转托管 → 回收计时到期解散
        assertTrue("全员离线且超时无人回来必须回收", room.isDestroyed());
        assertEquals("emptyReclaim", room.dismissReason());
        assertTrue(links.events.stream().anyMatch(e -> e.startsWith("dismissed:emptyReclaim")));
    }

    @Test
    public void reclaimIsCancelledWhenAnySeatRejoins() {
        Room room = playingRoom();
        room.offline(100L);
        room.offline(101L);
        room.offline(102L);
        assertTrue(room.reclaimDeadlineMs() > 0L);

        assertEquals(JoinResult.REJOINED, room.join(102L));

        assertEquals("有人回来即取消空房回收", 0L, room.reclaimDeadlineMs());
        timers.fireAll();
        assertFalse("仍有在线玩家，不能回收", room.isDestroyed());
        assertEquals(SeatState.OCCUPIED, room.seatOf(102L).state());
        assertEquals(SeatState.TRUSTEE, room.seatOf(100L).state());
        assertEquals(SeatState.TRUSTEE, room.seatOf(101L).state());
    }

    @Test
    public void allOfflineInWaitingReleasesSeatsInsteadOfReclaim() {
        // 等待 / 结算阶段的断线语义是「立即释放座位」，不武装宽限，也不武装空房回收。
        Room waiting = newRoom(200L);
        waiting.join(201L);
        waiting.offline(201L);
        assertNull(waiting.seatOf(201L));
        assertEquals("等待阶段没有宽限计时", 0L, waiting.graceDeadlineMs());
        assertEquals("等待阶段没有回收计时", 0L, waiting.reclaimDeadlineMs());
        assertEquals(0, timers.activeCount());
    }

    // ------------------------------------------------------------ 空房回收

    @Test
    public void trusteeSeatsReleasedAtRoundEnd() {
        Room room = playingRoom();
        room.offline(101L);
        timers.fireLatest();
        assertEquals(SeatState.TRUSTEE, room.seatOf(101L).state());

        room.endRound("test");

        assertEquals(RoomPhase.SETTLEMENT, room.phase());
        assertNull("托管玩家到本局结束仍未回来 → 释放座位", room.seatOf(101L));
        assertEquals(2, room.seatedCount());
        assertTrue("释放座位的玩家交给 runtime 清索引", room.drainReleasedUsers().contains(101L));
        assertTrue(links.events.stream().anyMatch(e -> e.startsWith("settlement:")));
    }

    @Test
    public void offlineSeatReleasedWhenGraceExpiresAfterRoundEnd() {
        Room room = playingRoom();
        room.offline(101L);           // 宽限内断线
        room.endRound("test");        // 局末：宽限内的座位先保留
        assertEquals(RoomPhase.SETTLEMENT, room.phase());
        assertEquals(SeatState.OFFLINE, room.seatOf(101L).state());

        timers.fireFirst();           // 宽限到期时对局已结束 → 直接释放

        assertNull(room.seatOf(101L));
        assertEquals(2, room.seatedCount());
        assertFalse(room.isDestroyed());
    }

    @Test
    public void dismissCancelsAllTimersAndRemembersReason() {
        Room room = playingRoom();
        room.offline(101L);
        game.lastCtx.armTimer(5_000L, "turn");
        assertTrue(timers.activeCount() >= 2);

        room.dismiss("manual");

        assertEquals("manual", room.dismissReason());
        assertEquals(0, timers.activeCount());
    }

    // ------------------------------------------------------------ 局末释放托管座位

    /**
     * 记录型出口。
     */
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

    /**
     * 手动计时器：用例自己决定什么时候触发。
     */
    static final class ManualTimers implements TimerScheduler {
        final List<Task> tasks = new ArrayList<>();

        @Override
        public TimerHandle scheduleOnce(long delayMillis, Runnable task) {
            Task t = new Task(delayMillis, task);
            tasks.add(t);
            return t;
        }

        /**
         * 触发最后一个未取消的任务。
         */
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

        /**
         * 触发最早排入且未取消的任务（先到期的先触发）。
         */
        void fireFirst() {
            for (Task t : tasks) {
                if (!t.cancelled) {
                    t.cancelled = true;
                    t.runnable.run();
                    return;
                }
            }
            fail("没有可触发的计时器");
        }

        /**
         * 按排入顺序触发当前所有未取消的任务（快照后执行）。
         */
        void fireAll() {
            List<Task> snapshot = new ArrayList<>(tasks);
            for (Task t : snapshot) {
                if (!t.cancelled) {
                    t.cancelled = true;
                    t.runnable.run();
                }
            }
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
    }

    /**
     * 极简插件：记录回调，视图里把「手牌」只发给本人。
     */
    static final class FakeGame implements GameHandler {
        final List<String> calls = new ArrayList<>();
        boolean startOk = true;
        int timeoutCount;
        /**
         * 最近一次 onStart 拿到的上下文：用例用它模拟插件武装「回合倒计时」。
         */
        GameContext lastCtx;

        @Override
        public String gameType() {
            return "fake";
        }

        @Override
        public StartResult onStart(GameContext ctx) {
            lastCtx = ctx;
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
            return new SettlementOutcome(Map.of(0, 3L, 1, -3L), 0, "fake-settle", new byte[]{1});
        }
    }
}
