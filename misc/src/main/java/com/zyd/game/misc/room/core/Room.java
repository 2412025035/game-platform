package com.zyd.game.misc.room.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.random.RandomGenerator;

/**
 * <b>一个房间的全部状态与规则编排</b>（纯逻辑，不含引擎 / 网络 / 数据库）。
 *
 * <h2>线程模型</h2> 非线程安全。所有方法必须由房间 actor 的串行上下文调用
 * （真实部署见 runtime 层；用例里单线程直接调用）。跨线程的入口只有
 * {@code RoomManager.submit(...)}，它把任务投递进 mailbox。
 *
 * <h2>职责</h2>
 * <ul>
 *   <li>座位与玩家索引；加入 / 重连 / 离开 / 准备；</li>
 *   <li>阶段状态机（{@link #transition} 带守卫，非法迁移不改变状态）；</li>
 *   <li>计时器代数：{@code armTimer} 递增代数，陈旧任务在 {@link #onTimerFired} 被丢弃；</li>
 *   <li>把游戏命令交给 {@link GameHandler}，把事件交给 {@link RoomLinks}。</li>
 * </ul>
 */
public final class Room {

    private final String roomId;
    private final RoomType roomType;
    private final GameHandler handler;
    private final RoomLinks links;
    private final TimerScheduler timers;
    private final LongSupplier nowMillis;
    private final RandomGenerator random;

    private final Seat[] seats;
    private final long ownerUserId;
    private final long createTimeMs;

    private RoomPhase phase = RoomPhase.WAITING;
    private int round;
    private long stateVersion;
    private long timerGeneration;
    private TimerScheduler.TimerHandle timerHandle;
    private String timerKind;
    private long deadlineMs;
    private int settlementVotes;
    private boolean destroyed;
    /** 插件私有状态（每房一份，见 {@link GameContext#state()}）。 */
    private Object pluginState;

    private final GameContext context = new Context();

    private Room(String roomId, RoomType roomType, GameHandler handler, RoomLinks links, TimerScheduler timers,
                 LongSupplier nowMillis, RandomGenerator random, long ownerUserId) {
        this.roomId = roomId;
        this.roomType = roomType;
        this.handler = Objects.requireNonNull(handler, "handler");
        this.links = Objects.requireNonNull(links, "links");
        this.timers = Objects.requireNonNull(timers, "timers");
        this.nowMillis = Objects.requireNonNull(nowMillis, "nowMillis");
        this.random = Objects.requireNonNull(random, "random");
        this.ownerUserId = ownerUserId;
        this.createTimeMs = nowMillis.getAsLong();
        this.seats = new Seat[roomType.maxSeats()];
        for (int i = 0; i < seats.length; i++) {
            seats[i] = Seat.empty(i);
        }
    }

    /**
     * 建房。
     *
     * @param roomId      房号
     * @param roomType    类型配置快照
     * @param handler     游戏插件
     * @param links       副作用出口
     * @param timers      计时器端口
     * @param nowMillis   时钟
     * @param random      安全随机源
     * @param ownerUserId 房主
     * @return 处于 {@code WAITING}、房主已占 0 号座位的房间
     */
    public static Room create(String roomId, RoomType roomType, GameHandler handler, RoomLinks links,
                              TimerScheduler timers, LongSupplier nowMillis, RandomGenerator random,
                              long ownerUserId) {
        if (roomId == null || roomId.isBlank()) {
            throw new IllegalArgumentException("roomId 不能为空");
        }
        Objects.requireNonNull(roomType, "roomType");
        Room room = new Room(roomId, roomType, handler, links, timers, nowMillis, random, ownerUserId);
        room.seats[0] = new Seat(0, ownerUserId, SeatState.OCCUPIED, 0L);
        room.stateVersion = 1;
        return room;
    }

    // ---------------------------------------------------------------- 只读

    /** 房号。 */
    public String roomId() {
        return roomId;
    }

    /** 类型配置快照。 */
    public RoomType roomType() {
        return roomType;
    }

    /** 当前阶段。 */
    public RoomPhase phase() {
        return phase;
    }

    /** 当前局数（{@code 0} 表示还没开过局）。 */
    public int round() {
        return round;
    }

    /** 状态版本。 */
    public long stateVersion() {
        return stateVersion;
    }

    /** 房主。 */
    public long ownerUserId() {
        return ownerUserId;
    }

    /** 建房时刻（epoch 毫秒）。 */
    public long createTimeMs() {
        return createTimeMs;
    }

    /** 当前计时器代数（用例断言用）。 */
    public long timerGeneration() {
        return timerGeneration;
    }

    /** 当前计时器的种类名；无计时器为 {@code null}。 */
    public String timerKind() {
        return timerKind;
    }

    /** 当前计时器的截止时刻（epoch 毫秒）；无计时器为 {@code 0}。 */
    public long deadlineMs() {
        return deadlineMs;
    }

    /** 是否已解散。 */
    public boolean isDestroyed() {
        return destroyed;
    }

    /** 座位数。 */
    public int seatCount() {
        return seats.length;
    }

    /** 座位快照（不可变列表）。 */
    public List<Seat> seats() {
        return List.of(seats);
    }

    /** 当前在座人数（含离线 / 托管）。 */
    public int seatedCount() {
        int n = 0;
        for (Seat s : seats) {
            if (s.seated()) {
                n++;
            }
        }
        return n;
    }

    /**
     * 查座位。
     *
     * @param userId 玩家
     * @return 座位快照；不在座返回 {@code null}
     */
    public Seat seatOf(long userId) {
        for (Seat s : seats) {
            if (s.seated() && s.userId() == userId) {
                return s;
            }
        }
        return null;
    }

    /**
     * 取该观察者的游戏视图。
     *
     * @param userId 观察者
     * @return 视图；不在座返回空视图
     */
    public GameView viewFor(long userId) {
        if (seatOf(userId) == null) {
            return GameView.empty();
        }
        return handler.viewFor(context, userId);
    }

    // ---------------------------------------------------------------- 玩家操作

    /**
     * 加入或重连（幂等）。
     *
     * <p>已在座的玩家：断线 / 托管状态恢复为占用或准备，并回调插件。
     * 新玩家：只在 {@code WAITING} / {@code SETTLEMENT} 且有 {@code EMPTY} 座位时成功。
     *
     * @param userId 玩家
     * @return 结果
     */
    public JoinResult join(long userId) {
        requireNotDestroyed();
        Seat existing = seatOf(userId);
        if (existing != null) {
            if (existing.state() == SeatState.OFFLINE || existing.state() == SeatState.TRUSTEE) {
                setSeat(existing.index(), userId, SeatState.OCCUPIED, 0L);
                bumpVersion();
                links.publishState(this);
                if (phase == RoomPhase.PLAYING) {
                    handler.onPlayerOnline(context, userId);
                }
            }
            return JoinResult.REJOINED;
        }
        if (phase != RoomPhase.WAITING && phase != RoomPhase.SETTLEMENT) {
            return JoinResult.GAME_IN_PROGRESS;
        }
        int free = firstEmptySeat();
        if (free < 0) {
            return JoinResult.ROOM_FULL;
        }
        setSeat(free, userId, SeatState.OCCUPIED, 0L);
        bumpVersion();
        links.publishState(this);
        return JoinResult.JOINED;
    }

    /**
     * 准备 / 取消准备（只在 {@code WAITING}）。
     *
     * @param userId 玩家
     * @return 是否接受
     */
    public boolean ready(long userId) {
        requireNotDestroyed();
        Seat seat = seatOf(userId);
        if (seat == null) {
            links.publishError(userId, RoomResultConst.NOT_IN_ROOM, "不在房间");
            return false;
        }
        if (phase != RoomPhase.WAITING) {
            links.publishError(userId, RoomResultConst.ILLEGAL_PHASE, "当前阶段不能准备: " + phase);
            return false;
        }
        SeatState next = seat.state() == SeatState.READY ? SeatState.OCCUPIED : SeatState.READY;
        setSeat(seat.index(), userId, next, 0L);
        bumpVersion();
        links.publishState(this);
        maybeStart();
        return true;
    }

    /**
     * 离开房间。对局中交给插件决定（插件可托管到局末）。
     *
     * @param userId 玩家
     * @return 是否接受
     */
    public boolean leave(long userId) {
        requireNotDestroyed();
        Seat seat = seatOf(userId);
        if (seat == null) {
            links.publishError(userId, RoomResultConst.NOT_IN_ROOM, "不在房间");
            return false;
        }
        if (phase == RoomPhase.PLAYING || phase == RoomPhase.STARTING) {
            handler.onPlayerExit(context, userId);
            return true;
        }
        releaseSeat(seat.index());
        bumpVersion();
        links.publishState(this);
        if (seatedCount() == 0) {
            dismiss("empty");
        }
        return true;
    }

    /**
     * 会话断开：标记离线并启动宽限（对局中）；不在对局中则直接释放。
     *
     * @param userId 玩家
     */
    public void offline(long userId) {
        if (destroyed) {
            return;
        }
        Seat seat = seatOf(userId);
        if (seat == null) {
            return;
        }
        if (phase == RoomPhase.PLAYING || phase == RoomPhase.STARTING) {
            setSeat(seat.index(), userId, SeatState.OFFLINE, nowMillis.getAsLong());
            bumpVersion();
            links.publishState(this);
            handler.onPlayerOffline(context, userId);
            armTimer(roomType.timeoutMs(TimeoutKinds.OFFLINE_GRACE, 60_000L), TimeoutKinds.OFFLINE_GRACE);
        } else {
            releaseSeat(seat.index());
            bumpVersion();
            links.publishState(this);
            if (seatedCount() == 0) {
                dismiss("empty");
            }
        }
    }

    /**
     * 再来一局投票（{@code SETTLEMENT} 阶段）。
     *
     * @param userId 玩家
     */
    public void voteNextRound(long userId) {
        requireNotDestroyed();
        if (phase != RoomPhase.SETTLEMENT) {
            links.publishError(userId, RoomResultConst.ILLEGAL_PHASE, "当前阶段不能投票: " + phase);
            return;
        }
        if (seatOf(userId) == null) {
            links.publishError(userId, RoomResultConst.NOT_IN_ROOM, "不在房间");
            return;
        }
        settlementVotes++;
        if (settlementVotes >= seatedCount()) {
            settlementVotes = 0;
            cancelTimer();
            if (transition(RoomPhase.SETTLEMENT, RoomPhase.STARTING)) {
                beginRound();
            }
        }
    }

    /**
     * 游戏命令入口（阶段与座位已校验）。
     *
     * @param userId 发送者
     * @param cmd    命令
     */
    public void command(long userId, GameCommand cmd) {
        requireNotDestroyed();
        if (phase != RoomPhase.PLAYING) {
            links.publishError(userId, RoomResultConst.ILLEGAL_PHASE, "当前阶段不能出牌: " + phase);
            return;
        }
        Seat seat = seatOf(userId);
        if (seat == null) {
            links.publishError(userId, RoomResultConst.NOT_IN_ROOM, "不在房间");
            return;
        }
        handler.onCommand(context, userId, cmd);
    }

    /**
     * 计时器到期（由 runtime 在房间上下文里调用）。
     *
     * @param generation 任务携带的代数
     * @param kind       种类名
     */
    public void onTimerFired(long generation, String kind) {
        if (destroyed) {
            return;
        }
        if (generation != timerGeneration) {
            return;
        }
        timerHandle = null;
        String firedKind = kind != null ? kind : timerKind;
        timerKind = null;
        deadlineMs = 0L;
        if (TimeoutKinds.OFFLINE_GRACE.equals(firedKind)) {
            markOfflineSeatsTrustee();
        }
        if (TimeoutKinds.SETTLEMENT.equals(firedKind)) {
            onSettlementTimeout();
            return;
        }
        handler.onTimeout(context, firedKind);
    }

    /** 解散房间。 */
    public void dismiss(String reason) {
        if (destroyed) {
            return;
        }
        cancelTimer();
        handler.onDestroy(context);
        destroyed = true;
        phase = RoomPhase.DISMISSED;
        links.publishDismissed(this, reason);
    }

    // ---------------------------------------------------------------- 内部：阶段

    private void maybeStart() {
        if (phase != RoomPhase.WAITING) {
            return;
        }
        int seated = seatedCount();
        if (seated < roomType.minSeats() || seated != roomType.maxSeats()) {
            return;
        }
        for (Seat s : seats) {
            if (s.seated() && s.state() != SeatState.READY) {
                return;
            }
        }
        transition(RoomPhase.WAITING, RoomPhase.STARTING);
        beginRound();
    }

    private void beginRound() {
        if (phase != RoomPhase.STARTING) {
            return;
        }
        round++;
        for (Seat s : seats) {
            if (s.seated() && s.state() == SeatState.READY) {
                setSeat(s.index(), s.userId(), SeatState.OCCUPIED, 0L);
            }
        }
        StartResult result = handler.onStart(context);
        if (!result.ok()) {
            transition(RoomPhase.STARTING, RoomPhase.WAITING);
            links.publishState(this);
            return;
        }
        bumpVersion();
        transition(RoomPhase.STARTING, RoomPhase.PLAYING);
        links.publishState(this);
    }

    /**
     * 受守卫的阶段迁移：只有 {@code phase == expected} 时才改为 {@code next}。
     *
     * @param expected 期望当前阶段
     * @param next     目标阶段
     * @return 是否成功
     */
    public boolean transition(RoomPhase expected, RoomPhase next) {
        if (phase != expected) {
            return false;
        }
        phase = next;
        return true;
    }

    /**
     * 结束本局：进入结算、调用插件、下发结算。
     *
     * @param reason 结束原因（日志用）
     */
    public void endRound(String reason) {
        if (phase != RoomPhase.PLAYING) {
            return;
        }
        cancelTimer();
        SettlementOutcome outcome = handler.settle(context);
        bumpVersion();
        transition(RoomPhase.PLAYING, RoomPhase.SETTLEMENT);
        settlementVotes = 0;
        links.publishSettlement(this, outcome);
        links.publishState(this);
        long waitMs = roomType.timeoutMs(TimeoutKinds.SETTLEMENT, 30_000L);
        armTimer(waitMs, TimeoutKinds.SETTLEMENT);
    }

    private void onSettlementTimeout() {
        if (phase != RoomPhase.SETTLEMENT) {
            return;
        }
        boolean matchOver = roomType.roundsPerMatch() > 0 && round >= roomType.roundsPerMatch();
        if (matchOver || seatedCount() < roomType.minSeats()) {
            resetToWaiting();
        } else if (transition(RoomPhase.SETTLEMENT, RoomPhase.STARTING)) {
            beginRound();
        }
    }

    private void resetToWaiting() {
        settlementVotes = 0;
        transition(RoomPhase.SETTLEMENT, RoomPhase.WAITING);
        bumpVersion();
        links.publishState(this);
        if (seatedCount() == 0) {
            dismiss("empty");
        }
    }

    // ---------------------------------------------------------------- 内部：计时器

    private void armTimer(long delayMillis, String kind) {
        cancelTimer();
        timerGeneration++;
        long generation = timerGeneration;
        timerKind = kind;
        deadlineMs = nowMillis.getAsLong() + delayMillis;
        timerHandle = timers.scheduleOnce(delayMillis, () -> onTimerFired(generation, kind));
    }

    private void cancelTimer() {
        timerGeneration++;
        if (timerHandle != null) {
            timerHandle.cancel();
            timerHandle = null;
        }
        timerKind = null;
        deadlineMs = 0L;
    }

    private void markOfflineSeatsTrustee() {
        for (Seat s : seats) {
            if (s.state() == SeatState.OFFLINE) {
                setSeat(s.index(), s.userId(), SeatState.TRUSTEE, s.offlineSinceMs());
            }
        }
        bumpVersion();
        links.publishState(this);
    }

    // ---------------------------------------------------------------- 内部：杂项

    private void setSeat(int index, long userId, SeatState state, long offlineSinceMs) {
        seats[index] = new Seat(index, userId, state, offlineSinceMs);
    }

    private void releaseSeat(int index) {
        seats[index] = Seat.empty(index);
    }

    private int firstEmptySeat() {
        for (Seat s : seats) {
            if (s.state() == SeatState.EMPTY) {
                return s.index();
            }
        }
        return -1;
    }

    private void bumpVersion() {
        stateVersion++;
    }

    private void requireNotDestroyed() {
        if (destroyed) {
            throw new IllegalStateException("房间已解散: " + roomId);
        }
    }

    // ---------------------------------------------------------------- 插件能力面

    private final class Context implements GameContext {

        @Override
        public String roomId() {
            return roomId;
        }

        @Override
        public int round() {
            return round;
        }

        @Override
        public long stateVersion() {
            return stateVersion;
        }

        @Override
        public List<Seat> seats() {
            return List.of(seats);
        }

        @Override
        public Seat seatOf(long userId) {
            return Room.this.seatOf(userId);
        }

        @Override
        public void send(long userId, String cmd, Object msg) {
            Seat seat = Room.this.seatOf(userId);
            if (seat == null || seat.state() == SeatState.OFFLINE) {
                return;
            }
            links.send(userId, cmd, msg);
        }

        @Override
        public void broadcast(String cmd, Object msg) {
            for (Seat s : seats) {
                if (s.seated() && s.state() != SeatState.OFFLINE) {
                    links.send(s.userId(), cmd, msg);
                }
            }
        }

        @Override
        public void armTimer(long delayMillis, String kind) {
            Room.this.armTimer(delayMillis, kind);
        }

        @Override
        public void cancelTimer() {
            Room.this.cancelTimer();
        }

        @Override
        public boolean transition(RoomPhase expected, RoomPhase next) {
            return Room.this.transition(expected, next);
        }

        @Override
        public void endRound() {
            Room.this.endRound("handler");
        }

        @Override
        public void error(long userId, int resultConst, String message) {
            links.publishError(userId, resultConst, message);
        }

        @Override
        public RandomGenerator random() {
            return random;
        }

        @Override
        public long nowMillis() {
            return nowMillis.getAsLong();
        }

        @Override
        public Object state() {
            return pluginState;
        }

        @Override
        public void setState(Object state) {
            pluginState = state;
        }
    }

    /** 仅供用例：判断某个座位是否可加入。 */
    Optional<Integer> firstJoinableSeat() {
        int i = firstEmptySeat();
        return i < 0 ? Optional.empty() : Optional.of(i);
    }

    /** 仅供用例：当前所有在座玩家 id。 */
    List<Long> seatedUserIds() {
        List<Long> ids = new ArrayList<>();
        for (Seat s : seats) {
            if (s.seated()) {
                ids.add(s.userId());
            }
        }
        return ids;
    }
}
