package com.zyd.game.misc.room.runtime;

import com.zyd.game.misc.room.core.GameCommand;
import com.zyd.game.misc.room.core.GameHandler;
import com.zyd.game.misc.room.core.JoinResult;
import com.zyd.game.misc.room.core.Room;
import com.zyd.game.misc.room.core.RoomLinks;
import com.zyd.game.misc.room.core.RoomMetrics;
import com.zyd.game.misc.room.core.RoomResultConst;
import com.zyd.game.misc.room.core.RoomType;
import com.zyd.game.misc.room.core.Seat;
import com.zyd.game.misc.room.core.SettlementFact;
import com.zyd.game.misc.room.core.SettlementOutcome;
import com.zyd.game.misc.room.core.TimerScheduler;
import com.zyd.game.misc.room.plugin.GamePlugin;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

/**
 * <b>房间表与房间任务入口</b>：房号分配、玩家 → 房间索引、容量控制、空闲回收。
 *
 * <h2>线程模型（与 core 的约定对齐）</h2>
 * {@link Room} 不是线程安全的。本类<b>不直接</b>改房间状态：每个操作都包成一个任务，
 * 交给 {@link RoomExecutor} 串行执行（生产实现是房间 actor；用例里是 {@link DirectRoomExecutor}）。
 * 因此本类的公开方法可以从任意线程调用，只有 {@code executor} 里的代码碰房间。
 *
 * <h2>为什么 executor 是接口</h2>
 * 这是路径 A（本地）与将来路径 B（跨服远程）的分界：监听器与房间核心只依赖
 * 「按 roomId 串行投递」这件事，不依赖 actor 还是 RPC
 * （见 {@code docs/plans/todo/room-framework-design-2026-12-17.md} §14 决策 0）。
 *
 * <h2>失败语义</h2>
 * 所有有返回值的操作直接返回 {@link RoomExecutor#execute} 的 future：拒绝、关闭、
 * 任务内异常都在 future 中可见，不再手工 completion。没有返回值的操作（离线 / 再来一局 /
 * 关闭清理）对失败显式记日志，不静默吞异常。
 */
public final class RoomManager {

    private static final Logger LOG = System.getLogger(RoomManager.class.getName());

    /** 关闭时等待全部解散任务收尾的上限（秒）。 */
    private static final long CLOSE_TIMEOUT_SECONDS = 5L;

    private final RoomExecutor executor;
    private final LinksFactory linksFactory;
    private final SettlementPort settlementPort;
    private final TimerScheduler.Factory timers;
    private final LongSupplier nowMillis;
    private final RandomGenerator random;
    private final RoomMetrics metrics;
    private final String roomIdNamespace;
    private final Map<String, RoomType> roomTypes = new ConcurrentHashMap<>();
    private final Map<String, GameHandler> gameHandlers = new ConcurrentHashMap<>();
    private final Map<String, Room> rooms = new ConcurrentHashMap<>();
    private final Map<Long, String> playerRoom = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> nextSeatNumber = new ConcurrentHashMap<>();
    private volatile boolean closed;

    /**
     * @param executor       房间任务执行器（actor / 直接同步）
     * @param linksFactory   推送出口工厂
     * @param settlementPort 结算端口
     * @param timers         计时器工厂（每个房间一个）
     * @param nowMillis      时钟
     * @param random         安全随机源
     */
    public RoomManager(RoomExecutor executor, LinksFactory linksFactory, SettlementPort settlementPort,
                       TimerScheduler.Factory timers, LongSupplier nowMillis, RandomGenerator random) {
        this(executor, linksFactory, settlementPort, timers, nowMillis, random, RoomMetrics.NOOP);
    }

    /**
     * @param executor       房间任务执行器（actor / 直接同步）
     * @param linksFactory   推送出口工厂
     * @param settlementPort 结算端口
     * @param timers         计时器工厂（每个房间一个）
     * @param nowMillis      时钟
     * @param random         安全随机源
     * @param metrics        指标出口（{@code null} 视为不采集）
     */
    public RoomManager(RoomExecutor executor, LinksFactory linksFactory, SettlementPort settlementPort,
                       TimerScheduler.Factory timers, LongSupplier nowMillis, RandomGenerator random,
                       RoomMetrics metrics) {
        this(executor, linksFactory, settlementPort, timers, nowMillis, random, metrics, "");
    }

    /**
     * @param executor        房间任务执行器（actor / 直接同步）
     * @param linksFactory    推送出口工厂
     * @param settlementPort  结算端口
     * @param timers          计时器工厂（每个房间一个）
     * @param nowMillis       时钟
     * @param random          安全随机源
     * @param metrics         指标出口（{@code null} 视为不采集）
     * @param roomIdNamespace 房号命名空间（跨服按快照版本/组/租约代次隔离）；空串保持 {@code typeId-n} 格式
     */
    public RoomManager(RoomExecutor executor, LinksFactory linksFactory, SettlementPort settlementPort,
                       TimerScheduler.Factory timers, LongSupplier nowMillis, RandomGenerator random,
                       RoomMetrics metrics, String roomIdNamespace) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.linksFactory = Objects.requireNonNull(linksFactory, "linksFactory");
        this.settlementPort = Objects.requireNonNull(settlementPort, "settlementPort");
        this.timers = Objects.requireNonNull(timers, "timers");
        this.nowMillis = Objects.requireNonNull(nowMillis, "nowMillis");
        this.random = Objects.requireNonNull(random, "random");
        this.metrics = metrics == null ? RoomMetrics.NOOP : metrics;
        this.roomIdNamespace = roomIdNamespace == null ? "" : roomIdNamespace.trim();
    }

    /**
     * 加入失败时给客户端的 resultConst（供监听器使用）；成功为 {@code 0}。
     */
    public static int resultConstOf(JoinResult result) {
        return switch (result) {
            case JOINED, REJOINED -> 0;
            case ROOM_FULL -> RoomResultConst.ROOM_FULL;
            case GAME_IN_PROGRESS -> RoomResultConst.GAME_IN_PROGRESS;
        };
    }

    /**
     * 注册一种房间类型。
     */
    public void registerRoomType(RoomType type) {
        Objects.requireNonNull(type, "type");
        RoomType previous = roomTypes.putIfAbsent(type.typeId(), type);
        if (previous != null) {
            throw new IllegalStateException("房间类型重复注册: " + type.typeId());
        }
    }

    /**
     * 查询已注册的房间类型。
     *
     * @param typeId 房型 id
     * @return 房型；未注册或为 {@code null} 时返回 {@code null}
     */
    public RoomType findRoomType(String typeId) {
        return typeId == null ? null : roomTypes.get(typeId);
    }

    /**
     * 注册一款游戏的规则插件。
     */
    public void registerGameHandler(GameHandler handler) {
        Objects.requireNonNull(handler, "handler");
        GameHandler previous = gameHandlers.putIfAbsent(handler.gameType(), handler);
        if (previous != null) {
            throw new IllegalStateException("游戏类型重复注册: " + handler.gameType());
        }
    }

    /**
     * 原子校验并注册一个游戏插件：每个房型的 {@code gameType} 必须在本插件中有对应处理器，
     * 且不与已注册项或插件内部重复。校验全部通过后才写入，失败不留下半套注册。
     */
    public void register(GamePlugin plugin) {
        Objects.requireNonNull(plugin, "plugin");
        List<RoomType> types = plugin.roomTypes();
        List<GameHandler> handlers = plugin.gameHandlers();
        if (types == null || handlers == null) {
            throw new IllegalArgumentException("插件房型与处理器列表不能为 null");
        }
        Map<String, RoomType> newTypes = new HashMap<>();
        for (RoomType type : types) {
            Objects.requireNonNull(type, "roomType");
            if (roomTypes.containsKey(type.typeId()) || newTypes.putIfAbsent(type.typeId(), type) != null) {
                throw new IllegalStateException("房间类型重复注册: " + type.typeId());
            }
        }
        Map<String, GameHandler> newHandlers = new HashMap<>();
        for (GameHandler handler : handlers) {
            Objects.requireNonNull(handler, "gameHandler");
            if (gameHandlers.containsKey(handler.gameType())
                    || newHandlers.putIfAbsent(handler.gameType(), handler) != null) {
                throw new IllegalStateException("游戏类型重复注册: " + handler.gameType());
            }
        }
        for (RoomType type : types) {
            if (!newHandlers.containsKey(type.gameType())) {
                throw new IllegalArgumentException("房型 " + type.typeId()
                        + " 缺少 gameType=" + type.gameType() + " 的处理器");
            }
        }
        roomTypes.putAll(newTypes);
        gameHandlers.putAll(newHandlers);
    }

    /**
     * 建房（房主占 0 号座位）。
     *
     * <p><b>并发安全</b>：房号计数器按房型独立 {@link AtomicInteger}，房表用
     * {@code putIfAbsent} 防冲突；多线程并发建房不会丢房或重号。
     *
     * <p>房号格式默认 {@code typeId-n}；构造时给了命名空间则为 {@code typeId-<namespace>-n}，
     * 供跨服按快照版本/组/租约代次隔离（否则新主会复用旧房号，使 {@code roomId#round} 幂等键相撞）。
     *
     * @param ownerUserId 房主
     * @param typeId      房间类型
     * @return 房号
     */
    public String createRoom(long ownerUserId, String typeId) {
        ensureOpen();
        RoomType type = requireType(typeId);
        GameHandler handler = requireHandler(type.gameType());
        String idPrefix = roomIdNamespace.isEmpty() ? typeId : typeId + "-" + roomIdNamespace;
        int n = nextSeatNumber.computeIfAbsent(idPrefix, key -> new AtomicInteger()).incrementAndGet();
        String roomId = idPrefix + "-" + n;
        RoomLinks links = new SettlementReportingLinks(linksFactory.create(roomId, type), roomId, type);
        Room room = Room.create(roomId, type, handler, links, timers.create(roomId),
                nowMillis, random, ownerUserId, metrics);
        Room previous = rooms.putIfAbsent(roomId, room);
        if (previous != null) {
            throw new IllegalStateException("房号冲突: " + roomId);
        }
        playerRoom.put(ownerUserId, roomId);
        metrics.roomCreated(type.typeId());
        return roomId;
    }

    /**
     * 加入 / 重连（幂等，串行执行）。
     *
     * @param roomId 房号
     * @param userId 玩家
     * @return 结果；房间不存在时立即完成 {@code GAME_IN_PROGRESS}
     */
    public CompletableFuture<JoinResult> join(String roomId, long userId) {
        if (rooms.get(roomId) == null) {
            return CompletableFuture.completedFuture(JoinResult.GAME_IN_PROGRESS);
        }
        return execute(roomId, room -> {
            JoinResult result = room.join(userId);
            if (result == JoinResult.JOINED || result == JoinResult.REJOINED) {
                playerRoom.put(userId, roomId);
            }
            return result;
        });
    }

    /**
     * 离开房间（串行执行）。
     *
     * @param roomId 房号
     * @param userId 玩家
     * @return 是否接受
     */
    public CompletableFuture<Boolean> leave(String roomId, long userId) {
        if (rooms.get(roomId) == null) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        return execute(roomId, room -> room.leave(userId));
    }

    /**
     * 准备 / 取消准备（串行执行）。
     *
     * @param roomId 房号
     * @param userId 玩家
     * @return 是否接受
     */
    public CompletableFuture<Boolean> ready(String roomId, long userId) {
        if (rooms.get(roomId) == null) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        return execute(roomId, room -> room.ready(userId));
    }

    /**
     * 再来一局投票（串行执行，无返回；失败记日志）。
     *
     * @param roomId 房号
     * @param userId 玩家
     */
    public void voteNextRound(String roomId, long userId) {
        if (rooms.get(roomId) == null) {
            return;
        }
        execute(roomId, room -> {
            room.voteNextRound(userId);
            return null;
        }).whenComplete((ignored, error) -> logIfFailed("voteNextRound", roomId, error));
    }

    /**
     * 游戏命令（串行执行）：交给房间的核心校验后由插件处理。
     *
     * <p>与其它操作一样只投递、不阻塞；回包由监听器在会话 lane 上做，
     * 游戏内的具体错误由插件经 {@code 3_200} 推送。
     *
     * @param roomId 房号
     * @param userId 玩家
     * @param cmd    游戏命令（cmd 字符串 + 已解析的载荷）
     * @return 完成信号；房间不存在、执行器拒绝或任务异常时失败完成
     */
    public CompletableFuture<Void> command(String roomId, long userId, GameCommand cmd) {
        if (rooms.get(roomId) == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("房间不存在: " + roomId));
        }
        return execute(roomId, room -> {
            room.command(userId, cmd);
            return null;
        });
    }

    /**
     * 会话断开（串行执行，无返回；失败记日志）。
     *
     * @param userId 玩家
     */
    public void offline(long userId) {
        String roomId = playerRoom.get(userId);
        if (roomId == null || rooms.get(roomId) == null) {
            return;
        }
        execute(roomId, room -> {
            room.offline(userId);
            return null;
        }).whenComplete((ignored, error) -> logIfFailed("offline", roomId, error));
    }

    /**
     * 房号查询。
     *
     * @param roomId 房号
     * @return 房间；不存在返回 {@code null}（只在诊断 / 投影读时使用）
     */
    public Room room(String roomId) {
        return rooms.get(roomId);
    }

    /**
     * 玩家所在房号。
     *
     * @param userId 玩家
     * @return 房号；不在房间返回 {@code null}
     */
    public String roomIdOf(long userId) {
        return playerRoom.get(userId);
    }

    /**
     * 当前房间数。
     */
    public int roomCount() {
        return rooms.size();
    }

    /**
     * 关闭：解散全部房间，之后拒绝新操作。
     *
     * <p><b>有界等待解散收尾</b>：解散要给在座玩家推一次通知，而通知寻址（区服 / 会话）由调用方持有，
     * 调用方常在 {@code close()} 返回后立刻清理；所以这里等全部解散任务完成（上限
     * {@value #CLOSE_TIMEOUT_SECONDS} 秒），超时只告警、不阻塞关停。已在房间任务上下文里调用时
     * 执行器内联执行，等待立即返回。
     */
    public void close() {
        closed = true;
        List<Room> snapshot = new ArrayList<>(rooms.values());
        List<CompletableFuture<Void>> pending = new ArrayList<>(snapshot.size());
        for (Room room : snapshot) {
            try {
                pending.add(executor.<Void>execute(room.roomId(), () -> {
                    room.dismiss("managerClose");
                    return null;
                }).whenComplete((ignored, error) -> logIfFailed("close", room.roomId(), error)));
            } catch (RuntimeException e) {
                // 关服链路：执行器可能已停，房间状态随进程消失，不阻塞其它房间。
                LOG.log(Level.WARNING, "房间关闭任务提交失败 roomId=" + room.roomId(), e);
            }
        }
        rooms.clear();
        playerRoom.clear();
        if (pending.isEmpty()) {
            return;
        }
        try {
            CompletableFuture.allOf(pending.toArray(new CompletableFuture<?>[0]))
                    .get(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            LOG.log(Level.WARNING, "房间关闭任务超时 pending=" + pending.size());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            // 单个任务的失败已由它自己的 logIfFailed 记录。
        }
    }

    /**
     * 由房间在解散时回调，清掉两张表并记一次解散指标。
     *
     * <p>可能来自 {@code execute} 任务结束的清理，也可能来自计时器回调（回收 / 结算超时）里的
     * {@code publishDismissed}：用 {@code rooms.remove(key, value)} 的返回值保证指标只记一次。
     */
    void onRoomDismissed(Room room) {
        if (rooms.remove(room.roomId(), room)) {
            String reason = room.dismissReason();
            metrics.roomDismissed(room.roomType().typeId(), reason == null ? "" : reason);
        }
        playerRoom.values().removeIf(room.roomId()::equals);
        room.drainReleasedUsers();
    }

    /**
     * 把房间操作包成执行器任务：任务内清理释放索引 / 摘表，异常如实兑现到 future。
     */
    private <T> CompletableFuture<T> execute(String roomId, Function<Room, T> work) {
        Room room = rooms.get(roomId);
        if (room == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("房间不存在: " + roomId));
        }
        if (closed) {
            return CompletableFuture.failedFuture(new IllegalStateException("RoomManager 已关闭"));
        }
        Supplier<T> task = () -> {
            try {
                return work.apply(room);
            } finally {
                if (room.isDestroyed()) {
                    onRoomDismissed(room);
                } else {
                    // 座位可能在任务里被释放（离线 / 离开 / 局末释放托管），同步清掉玩家索引。
                    for (long released : room.drainReleasedUsers()) {
                        playerRoom.remove(released, roomId);
                    }
                }
            }
        };
        try {
            return executor.execute(roomId, task);
        } catch (RuntimeException e) {
            // 拒绝（邮箱满 / 运行时关闭）：调用方看到失败 future，不静默丢弃。
            return CompletableFuture.failedFuture(new IllegalStateException("房间忙，任务被拒: " + roomId, e));
        }
    }

    private static void logIfFailed(String action, String roomId, Throwable error) {
        if (error != null) {
            LOG.log(Level.WARNING, "房间后台操作失败 action=" + action + " roomId=" + roomId, error);
        }
    }

    private RoomType requireType(String typeId) {
        RoomType type = roomTypes.get(typeId);
        if (type == null) {
            throw new IllegalArgumentException("未注册的房间类型: " + typeId);
        }
        return type;
    }

    private GameHandler requireHandler(String gameType) {
        GameHandler handler = gameHandlers.get(gameType);
        if (handler == null) {
            throw new IllegalArgumentException("未注册的游戏类型: " + gameType);
        }
        return handler;
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("RoomManager 已关闭");
        }
    }

    /**
     * 把房间的结算事件转给结算端口，其余事件原样透传。
     */
    private final class SettlementReportingLinks implements RoomLinks {
        private final RoomLinks delegate;
        private final String roomId;
        private final RoomType roomType;

        SettlementReportingLinks(RoomLinks delegate, String roomId, RoomType roomType) {
            this.delegate = delegate;
            this.roomId = roomId;
            this.roomType = roomType;
        }

        /**
         * 在座座位 → 玩家 id；离线的座位也在里面（结算按座位，不按在线状态）。
         */
        private static Map<Integer, Long> seatUsers(Room room) {
            Map<Integer, Long> seats = new HashMap<>();
            for (Seat seat : room.seats()) {
                if (seat.seated()) {
                    seats.put(seat.index(), seat.userId());
                }
            }
            return seats;
        }

        @Override
        public void send(long userId, String cmd, Object msg) {
            delegate.send(userId, cmd, msg);
        }

        @Override
        public void broadcast(String cmd, Object msg) {
            delegate.broadcast(cmd, msg);
        }

        @Override
        public void publishState(Room room) {
            delegate.publishState(room);
        }

        @Override
        public void publishSettlement(Room room, SettlementOutcome outcome) {
            // 先落库再下发：落库失败也要下发（端口负责幂等与对账，见设计 §8）。
            try {
                settlementPort.settled(SettlementFact.of(roomId, roomType.typeId(), room.round(),
                        seatUsers(room), outcome));
            } finally {
                delegate.publishSettlement(room, outcome);
            }
        }

        @Override
        public void publishDismissed(Room room, String reason) {
            // 计时器回调（空闲回收 / 结算超时）不经过 execute 任务的 finally，必须在这里摘表。
            onRoomDismissed(room);
            delegate.publishDismissed(room, reason);
        }

        @Override
        public void publishError(long userId, int resultConst, String message) {
            delegate.publishError(userId, resultConst, message);
        }
    }
}
