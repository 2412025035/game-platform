package com.zyd.game.misc.room.core;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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
 *   <li>框架维护计时（离线宽限、空房回收）：独立槽位，不覆盖对局倒计时；</li>
 *   <li>把游戏命令交给 {@link GameHandler}，把事件交给 {@link RoomLinks}。</li>
 * </ul>
 *
 * <h2>三个计时槽位</h2>
 * <ul>
 *   <li><b>对局 / 结算计时</b>（{@code timer*}）：插件 {@code armTimer} 与结算倒计时共用，
 *       到期回调插件 {@link GameHandler#onTimeout} 或框架的结算处理；</li>
 *   <li><b>离线宽限</b>（{@code grace*}）：每个断线座位从 {@code offlineSinceMs} 起算，
 *       最早到期者触发；到期把宽限内没回来的座位转 {@code TRUSTEE}；</li>
 *   <li><b>空房回收</b>（{@code reclaim*}）：所有在座座位都离线或托管时武装；
 *       到期仍无人回来就解散房间；任一座位重连即取消。</li>
 * </ul>
 * 三个槽位各自带代数，取消 / 重新武装都会递增，陈旧任务一律丢弃。
 */
public final class Room {

    private final String roomId;
    private final RoomType roomType;
    private final GameHandler handler;
    private final RoomLinks links;
    private final TimerScheduler timers;
    private final LongSupplier nowMillis;
    private final RandomGenerator random;
    private final RoomMetrics metrics;

    private final Seat[] seats;
    private final long ownerUserId;
    private final long createTimeMs;
    /**
     * 自上次被 runtime 取走以来释放过座位的玩家（用于清理玩家 → 房间索引）。
     */
    private final Set<Long> releasedUsers = new LinkedHashSet<>();
    private final GameContext context = new Context();
    private RoomPhase phase = RoomPhase.WAITING;
    private int round;
    private long stateVersion;
    private TimerScheduler.TimerHandle timerHandle;
    private String timerKind;
    /**
     * 对局 / 结算计时槽位（插件与框架结算共用）。
     */
    private long timerGeneration;
    private long timerDeadlineMs;
    /**
     * 离线宽限槽位。
     */
    private long graceGeneration;
    private TimerScheduler.TimerHandle graceHandle;
    private long graceDeadlineMs;
    /**
     * 空房回收槽位。
     */
    private long reclaimGeneration;
    private TimerScheduler.TimerHandle reclaimHandle;
    private int settlementVotes;
    private boolean destroyed;
    private long reclaimDeadlineMs;
    private String dismissReason;
    private long roundStartMs;
    /**
     * 插件私有状态（每房一份，见 {@link GameContext#state()}）。
     */
    private Object pluginState;

    private Room(String roomId, RoomType roomType, GameHandler handler, RoomLinks links, TimerScheduler timers,
                 LongSupplier nowMillis, RandomGenerator random, long ownerUserId, RoomMetrics metrics) {
        this.roomId = roomId;
        this.roomType = roomType;
        this.handler = Objects.requireNonNull(handler, "handler");
        this.links = Objects.requireNonNull(links, "links");
        this.timers = Objects.requireNonNull(timers, "timers");
        this.nowMillis = Objects.requireNonNull(nowMillis, "nowMillis");
        this.random = Objects.requireNonNull(random, "random");
        this.metrics = metrics == null ? RoomMetrics.NOOP : metrics;
        this.ownerUserId = ownerUserId;
        this.createTimeMs = nowMillis.getAsLong();
        this.seats = new Seat[roomType.maxSeats()];
        for (int i = 0; i < seats.length; i++) {
            seats[i] = Seat.empty(i);
        }
    }

    /**
     * 建房（不采集指标，等价于传入 {@link RoomMetrics#NOOP}）。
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
        return create(roomId, roomType, handler, links, timers, nowMillis, random, ownerUserId, RoomMetrics.NOOP);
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
     * @param metrics     指标出口（{@code null} 视为不采集）
     * @return 处于 {@code WAITING}、房主已占 0 号座位的房间
     */
    public static Room create(String roomId, RoomType roomType, GameHandler handler, RoomLinks links,
                              TimerScheduler timers, LongSupplier nowMillis, RandomGenerator random,
                              long ownerUserId, RoomMetrics metrics) {
        if (roomId == null || roomId.isBlank()) {
            throw new IllegalArgumentException("roomId 不能为空");
        }
        Objects.requireNonNull(roomType, "roomType");
        Room room = new Room(roomId, roomType, handler, links, timers, nowMillis, random, ownerUserId, metrics);
        room.seats[0] = new Seat(0, ownerUserId, SeatState.OCCUPIED, 0L);
        room.stateVersion = 1;
        return room;
    }

    // ---------------------------------------------------------------- 只读

    private static long earlier(long current, long candidate) {
        if (candidate <= 0L) {
            return current;
        }
        return current <= 0L || candidate < current ? candidate : current;
    }

    /**
     * 房号。
     */
    public String roomId() {
        return roomId;
    }

    /**
     * 类型配置快照。
     */
    public RoomType roomType() {
        return roomType;
    }

    /**
     * 当前阶段。
     */
    public RoomPhase phase() {
        return phase;
    }

    /**
     * 当前局数（{@code 0} 表示还没开过局）。
     */
    public int round() {
        return round;
    }

    /**
     * 状态版本。
     */
    public long stateVersion() {
        return stateVersion;
    }

    /**
     * 房主。
     */
    public long ownerUserId() {
        return ownerUserId;
    }

    /**
     * 建房时刻（epoch 毫秒）。
     */
    public long createTimeMs() {
        return createTimeMs;
    }

    /**
     * 当前插件计时器代数（用例断言用）。
     */
    public long timerGeneration() {
        return timerGeneration;
    }

    /**
     * 当前插件计时器的种类名；无计时器为 {@code null}。
     */
    public String timerKind() {
        return timerKind;
    }

    /**
     * 当前插件计时器的截止时刻（epoch 毫秒）；无计时器为 {@code 0}。
     */
    public long timerDeadlineMs() {
        return timerDeadlineMs;
    }

    /**
     * 离线宽限截止时刻（epoch 毫秒）；没有离线座位为 {@code 0}。
     */
    public long graceDeadlineMs() {
        return graceDeadlineMs;
    }

    /**
     * 空房回收截止时刻（epoch 毫秒）；未武装为 {@code 0}。
     */
    public long reclaimDeadlineMs() {
        return reclaimDeadlineMs;
    }

    /**
     * 下一个会到期的截止时刻（epoch 毫秒）：对局 / 结算计时、离线宽限、空房回收三者取最早。
     *
     * <p>{@code 2_100 RoomStateNotify.deadlineMs} 用它做倒计时展示；都没有时为 {@code 0}。
     */
    public long deadlineMs() {
        long earliest = 0L;
        earliest = earlier(earliest, timerDeadlineMs);
        earliest = earlier(earliest, graceDeadlineMs);
        earliest = earlier(earliest, reclaimDeadlineMs);
        return earliest;
    }

    /**
     * 是否已解散。
     */
    public boolean isDestroyed() {
        return destroyed;
    }

    /**
     * 解散原因；未解散为 {@code null}。
     */
    public String dismissReason() {
        return dismissReason;
    }

    /**
     * 座位数。
     */
    public int seatCount() {
        return seats.length;
    }

    /**
     * 座位快照（不可变列表）。
     */
    public List<Seat> seats() {
        return List.of(seats);
    }

    /**
     * 当前在座人数（含离线 / 托管）。
     */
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
     * 取走「自上次调用以来被释放座位的玩家 id」，并清空累计。
     *
     * <p>座位释放可能发生在任何任务里（离线、离开、局末释放托管座位）；runtime 在每个
     * 房间任务结束时调用本方法，把 {@code userId → roomId} 索引里残留的项清掉。
     *
     * @return 玩家 id 列表（无释放时为空）
     */
    public List<Long> drainReleasedUsers() {
        if (releasedUsers.isEmpty()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>(releasedUsers);
        releasedUsers.clear();
        return ids;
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
     * <p>已在座的玩家：断线 / 托管状态恢复为占用，取消空房回收并重新计算剩余离线座位的宽限，
     * 回调插件。新玩家：只在 {@code WAITING} / {@code SETTLEMENT} 且有 {@code EMPTY} 座位时成功。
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
                cancelReclaim();
                armGraceForEarliestOfflineSeat();
                if (phase == RoomPhase.PLAYING) {
                    handler.onPlayerOnline(context, userId);
                }
            }
            // 重连只走全量同步：跨服房间收不到会话断开，座位可能仍是在座状态，
            // 重新进房也必须回放一次 2_100，否则客户端拿不到手牌与轮次。
            links.publishState(this);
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
            fail(userId, RoomResultConst.NOT_IN_ROOM, "不在房间");
            return false;
        }
        if (phase != RoomPhase.WAITING) {
            fail(userId, RoomResultConst.ILLEGAL_PHASE, "当前阶段不能准备: " + phase);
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
            fail(userId, RoomResultConst.NOT_IN_ROOM, "不在房间");
            return false;
        }
        if (phase == RoomPhase.PLAYING || phase == RoomPhase.STARTING) {
            handler.onPlayerExit(context, userId);
            return true;
        }
        releaseSeat(seat.index());
        bumpVersion();
        links.publishState(this);
        armGraceForEarliestOfflineSeat();
        if (seatedCount() == 0) {
            dismiss("empty");
        }
        return true;
    }

    /**
     * 会话断开：对局中标记离线并启动宽限（<b>不打断</b>对局倒计时）；不在对局中则直接释放。
     *
     * <p>宽限到期的座位转托管；所有在座座位都不在线时另起空房回收倒计时（见设计 §7）。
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
            if (seat.state() == SeatState.OCCUPIED || seat.state() == SeatState.READY) {
                setSeat(seat.index(), userId, SeatState.OFFLINE, nowMillis.getAsLong());
                bumpVersion();
                links.publishState(this);
                handler.onPlayerOffline(context, userId);
            }
            armGraceForEarliestOfflineSeat();
            armReclaimIfAllOffline();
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
            fail(userId, RoomResultConst.ILLEGAL_PHASE, "当前阶段不能投票: " + phase);
            return;
        }
        if (seatOf(userId) == null) {
            fail(userId, RoomResultConst.NOT_IN_ROOM, "不在房间");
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
            fail(userId, RoomResultConst.ILLEGAL_PHASE, "当前阶段不能出牌: " + phase);
            return;
        }
        Seat seat = seatOf(userId);
        if (seat == null) {
            fail(userId, RoomResultConst.NOT_IN_ROOM, "不在房间");
            return;
        }
        handler.onCommand(context, userId, cmd);
    }

    /**
     * 插件计时器到期（由 runtime 在房间上下文里调用）。
     *
     * @param generation 任务携带的代数
     * @param kind       种类名
     */
    public void onTimerFired(long generation, String kind) {
        if (destroyed) {
            return;
        }
        if (generation != timerGeneration) {
            metrics.timerStaleDropped();
            return;
        }
        timerHandle = null;
        String firedKind = kind != null ? kind : timerKind;
        timerKind = null;
        timerDeadlineMs = 0L;
        if (TimeoutKinds.SETTLEMENT.equals(firedKind)) {
            onSettlementTimeout();
            return;
        }
        if (TimeoutKinds.OFFLINE_GRACE.equals(firedKind) || TimeoutKinds.EMPTY_RECLAIM.equals(firedKind)) {
            // 框架维护类计时器有独立槽位（grace* / reclaim*），不该出现在插件槽位；真走到这里就丢弃。
            return;
        }
        handler.onTimeout(context, firedKind);
    }

    /**
     * 解散房间。
     */
    public void dismiss(String reason) {
        if (destroyed) {
            return;
        }
        cancelTimer();
        cancelGrace();
        cancelReclaim();
        handler.onDestroy(context);
        destroyed = true;
        phase = RoomPhase.DISMISSED;
        dismissReason = reason;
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
        roundStartMs = nowMillis.getAsLong();
        metrics.gameStarted(roomType.typeId());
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
     * <p>结算事实<b>先</b>按含托管座位的完整座位表发出（结算按座位，不按在线状态），
     * <b>再</b>释放本局结束后仍未回来的托管座位（设计 §7），最后把新状态推给全房。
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
        metrics.gameSettled(roomType.typeId(), Math.max(0L, nowMillis.getAsLong() - roundStartMs));
        // 托管玩家到本局结束还没回来：释放座位、通知全房（顺序在结算下发之后，保证他们仍拿到结算）。
        boolean released = releaseTrusteeSeats();
        if (released) {
            bumpVersion();
        }
        links.publishState(this);
        if (seatedCount() == 0) {
            dismiss("empty");
            return;
        }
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

    // ---------------------------------------------------------------- 内部：插件计时器

    private void armTimer(long delayMillis, String kind) {
        cancelTimer();
        timerGeneration++;
        long generation = timerGeneration;
        timerKind = kind;
        timerDeadlineMs = nowMillis.getAsLong() + delayMillis;
        timerHandle = timers.scheduleOnce(delayMillis, () -> onTimerFired(generation, kind));
    }

    private void cancelTimer() {
        timerGeneration++;
        if (timerHandle != null) {
            timerHandle.cancel();
            timerHandle = null;
        }
        timerKind = null;
        timerDeadlineMs = 0L;
    }

    // ---------------------------------------------------------------- 内部：离线宽限（独立槽位）

    private long offlineGraceMs() {
        return roomType.timeoutMs(TimeoutKinds.OFFLINE_GRACE, TimeoutKinds.DEFAULT_OFFLINE_GRACE_MS);
    }

    private void cancelGrace() {
        graceGeneration++;
        if (graceHandle != null) {
            graceHandle.cancel();
            graceHandle = null;
        }
        graceDeadlineMs = 0L;
    }

    /**
     * 以「最早到期的离线座位」重新武装宽限计时；没有离线座位则只取消。
     */
    private void armGraceForEarliestOfflineSeat() {
        cancelGrace();
        long graceMs = offlineGraceMs();
        long earliest = Long.MAX_VALUE;
        for (Seat s : seats) {
            if (s.state() == SeatState.OFFLINE) {
                long due = s.offlineSinceMs() + graceMs;
                if (due < earliest) {
                    earliest = due;
                }
            }
        }
        if (earliest == Long.MAX_VALUE) {
            return;
        }
        long generation = graceGeneration;
        graceDeadlineMs = earliest;
        long delay = Math.max(0L, earliest - nowMillis.getAsLong());
        graceHandle = timers.scheduleOnce(delay, () -> onGraceFired(generation));
    }

    /**
     * 宽限到期：把此刻应当到期的离线座位转托管；若对局已结束（结算 / 等待阶段）则直接释放。
     * 还可能有断线更晚的座位，重新武装到下一个最早到期者。
     */
    private void onGraceFired(long generation) {
        if (destroyed || generation != graceGeneration) {
            return;
        }
        graceHandle = null;
        long due = graceDeadlineMs;
        graceDeadlineMs = 0L;
        long graceMs = offlineGraceMs();
        boolean changed = false;
        int trustees = 0;
        for (Seat s : seats) {
            if (s.state() == SeatState.OFFLINE && s.offlineSinceMs() + graceMs <= due) {
                if (phase == RoomPhase.PLAYING || phase == RoomPhase.STARTING) {
                    setSeat(s.index(), s.userId(), SeatState.TRUSTEE, s.offlineSinceMs());
                    trustees++;
                } else {
                    releaseSeat(s.index());
                }
                changed = true;
            }
        }
        if (trustees > 0) {
            metrics.trusteeActivated(trustees);
        }
        if (changed) {
            bumpVersion();
            links.publishState(this);
        }
        armGraceForEarliestOfflineSeat();
        if (seatedCount() == 0) {
            dismiss("empty");
            return;
        }
        armReclaimIfAllOffline();
    }

    // ---------------------------------------------------------------- 内部：空房回收（独立槽位）

    private long emptyReclaimMs() {
        return roomType.timeoutMs(TimeoutKinds.EMPTY_RECLAIM, TimeoutKinds.DEFAULT_EMPTY_RECLAIM_MS);
    }

    private void cancelReclaim() {
        reclaimGeneration++;
        if (reclaimHandle != null) {
            reclaimHandle.cancel();
            reclaimHandle = null;
        }
        reclaimDeadlineMs = 0L;
    }

    /**
     * 所有在座座位都不在线（离线或托管）且对局进行中时武装回收；已武装则保留原截止时刻。
     */
    private void armReclaimIfAllOffline() {
        if (destroyed || reclaimHandle != null) {
            return;
        }
        if (phase != RoomPhase.PLAYING && phase != RoomPhase.STARTING) {
            return;
        }
        int seated = 0;
        for (Seat s : seats) {
            if (!s.seated()) {
                continue;
            }
            seated++;
            if (s.state() != SeatState.OFFLINE && s.state() != SeatState.TRUSTEE) {
                return;
            }
        }
        if (seated == 0) {
            return;
        }
        long reclaimMs = emptyReclaimMs();
        long generation = ++reclaimGeneration;
        reclaimDeadlineMs = nowMillis.getAsLong() + reclaimMs;
        reclaimHandle = timers.scheduleOnce(reclaimMs, () -> onReclaimFired(generation));
    }

    private void onReclaimFired(long generation) {
        if (destroyed || generation != reclaimGeneration) {
            return;
        }
        reclaimHandle = null;
        reclaimDeadlineMs = 0L;
        dismiss("emptyReclaim");
    }

    /**
     * 释放全部 {@code TRUSTEE} 座位；返回是否有释放。
     */
    private boolean releaseTrusteeSeats() {
        boolean any = false;
        for (Seat s : seats) {
            if (s.state() == SeatState.TRUSTEE) {
                releaseSeat(s.index());
                any = true;
            }
        }
        return any;
    }

    // ---------------------------------------------------------------- 内部：杂项

    private void setSeat(int index, long userId, SeatState state, long offlineSinceMs) {
        seats[index] = new Seat(index, userId, state, offlineSinceMs);
    }

    private void releaseSeat(int index) {
        Seat seat = seats[index];
        if (seat.seated()) {
            releasedUsers.add(seat.userId());
        }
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

    /**
     * 框架拒绝一次操作：先记指标再通知本人（不改变局面）。
     */
    private void fail(long userId, int resultConst, String message) {
        metrics.cmdRejected(resultConst);
        links.publishError(userId, resultConst, message);
    }

    // ---------------------------------------------------------------- 插件能力面

    /**
     * 仅供用例：判断某个座位是否可加入。
     */
    Optional<Integer> firstJoinableSeat() {
        int i = firstEmptySeat();
        return i < 0 ? Optional.empty() : Optional.of(i);
    }

    /**
     * 仅供用例：当前所有在座玩家 id。
     */
    List<Long> seatedUserIds() {
        List<Long> ids = new ArrayList<>();
        for (Seat s : seats) {
            if (s.seated()) {
                ids.add(s.userId());
            }
        }
        return ids;
    }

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
            fail(userId, resultConst, message);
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
}
