package com.zyd.game.misc.room.runtime;

import com.zyd.game.misc.room.core.GameCommand;
import com.zyd.game.misc.room.core.GameHandler;
import com.zyd.game.misc.room.core.JoinResult;
import com.zyd.game.misc.room.core.Room;
import com.zyd.game.misc.room.core.RoomLinks;
import com.zyd.game.misc.room.core.RoomMetrics;
import com.zyd.game.misc.room.core.RoomResultConst;
import com.zyd.game.misc.room.core.RoomType;
import com.zyd.game.misc.room.core.SettlementFact;
import com.zyd.game.misc.room.core.SettlementOutcome;
import com.zyd.game.misc.room.core.TimerScheduler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.random.RandomGenerator;

/**
 * <b>房间表与房间任务入口</b>：房号分配、玩家 → 房间索引、容量控制、空闲回收。
 *
 * <h2>线程模型（与 core 的约定对齐）</h2>
 * {@link Room} 不是线程安全的。本类<b>不直接</b>改房间状态：每个操作都包成一个任务，
 * 交给 {@link RoomExecutor} 串行执行（生产实现是房间 actor；用例里是同步执行器）。
 * 因此本类的公开方法可以从任意线程调用，只有 {@code executor} 里的代码碰房间。
 *
 * <h2>为什么 executor 是接口</h2>
 * 这是路径 A（本地）与将来路径 B（跨服远程）的分界：监听器与房间核心只依赖
 * 「按 roomId 串行投递」这件事，不依赖 actor 还是 RPC
 * （见 {@code docs/plans/todo/room-framework-design-2026-12-17.md} §14 决策 0）。
 */
public final class RoomManager {

    private final RoomExecutor executor;
    private final LinksFactory linksFactory;
    private final SettlementPort settlementPort;
    private final TimerScheduler.Factory timers;
    private final LongSupplier nowMillis;
    private final RandomGenerator random;
    private final RoomMetrics metrics;
    private final Map<String, RoomType> roomTypes = new ConcurrentHashMap<>();
    private final Map<String, GameHandler> gameHandlers = new ConcurrentHashMap<>();
    private final Map<String, Room> rooms = new ConcurrentHashMap<>();
    private final Map<Long, String> playerRoom = new ConcurrentHashMap<>();
    private final Map<String, Integer> nextSeatNumber = new HashMap<>();
    private volatile boolean closed;
    /**
     * @param executor       房间任务执行器（actor / 同步）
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
     * @param executor       房间任务执行器（actor / 同步）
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
        this.executor = Objects.requireNonNull(executor, "executor");
        this.linksFactory = Objects.requireNonNull(linksFactory, "linksFactory");
        this.settlementPort = Objects.requireNonNull(settlementPort, "settlementPort");
        this.timers = Objects.requireNonNull(timers, "timers");
        this.nowMillis = Objects.requireNonNull(nowMillis, "nowMillis");
        this.random = Objects.requireNonNull(random, "random");
        this.metrics = metrics == null ? RoomMetrics.NOOP : metrics;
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
     * 建房（房主占 0 号座位）。
     *
     * @param ownerUserId 房主
     * @param typeId      房间类型
     * @return 房号
     */
    public String createRoom(long ownerUserId, String typeId) {
        ensureOpen();
        RoomType type = requireType(typeId);
        GameHandler handler = requireHandler(type.gameType());
        int n = nextSeatNumber.merge(typeId, 1, Integer::sum);
        String roomId = typeId + "-" + n;
        RoomLinks links = new SettlementReportingLinks(linksFactory.create(roomId, type), roomId, type);
        Room room = Room.create(roomId, type, handler, links, timers.create(roomId),
                nowMillis, random, ownerUserId, metrics);
        rooms.put(roomId, room);
        playerRoom.put(ownerUserId, roomId);
        metrics.roomCreated(type.typeId());
        return roomId;
    }

    /**
     * 加入 / 重连（幂等，串行执行）。
     *
     * @param roomId 房号
     * @param userId 玩家
     * @return 结果；房间不存在时立即完成 {@code ROOM_FULL} 之外的结果由 {@link Room#join} 决定
     */
    public CompletableFuture<JoinResult> join(String roomId, long userId) {
        CompletableFuture<JoinResult> future = new CompletableFuture<>();
        Room room = rooms.get(roomId);
        if (room == null) {
            future.complete(JoinResult.GAME_IN_PROGRESS);
            return future;
        }
        submit(roomId, () -> {
            JoinResult result = room.join(userId);
            if (result == JoinResult.JOINED || result == JoinResult.REJOINED) {
                playerRoom.put(userId, roomId);
            }
            future.complete(result);
        });
        return future;
    }

    /**
     * 离开房间（串行执行）。
     *
     * @param roomId 房号
     * @param userId 玩家
     * @return 是否接受
     */
    public CompletableFuture<Boolean> leave(String roomId, long userId) {
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        Room room = rooms.get(roomId);
        if (room == null) {
            future.complete(Boolean.FALSE);
            return future;
        }
        submit(roomId, () -> future.complete(room.leave(userId)));
        return future;
    }

    /**
     * 准备 / 取消准备（串行执行）。
     *
     * @param roomId 房号
     * @param userId 玩家
     * @return 是否接受
     */
    public CompletableFuture<Boolean> ready(String roomId, long userId) {
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        Room room = rooms.get(roomId);
        if (room == null) {
            future.complete(Boolean.FALSE);
            return future;
        }
        submit(roomId, () -> future.complete(room.ready(userId)));
        return future;
    }

    /**
     * 再来一局投票（串行执行）。
     *
     * @param roomId 房号
     * @param userId 玩家
     */
    public void voteNextRound(String roomId, long userId) {
        Room room = rooms.get(roomId);
        if (room == null) {
            return;
        }
        submit(roomId, () -> room.voteNextRound(userId));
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
     * @return 完成信号；房间不存在或执行器拒绝时异常完成
     */
    public CompletableFuture<Void> command(String roomId, long userId, GameCommand cmd) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        Room room = rooms.get(roomId);
        if (room == null) {
            future.completeExceptionally(new IllegalArgumentException("房间不存在: " + roomId));
            return future;
        }
        try {
            submit(roomId, () -> {
                try {
                    room.command(userId, cmd);
                    future.complete(null);
                } catch (RuntimeException e) {
                    future.completeExceptionally(e);
                }
            });
        } catch (IllegalStateException e) {
            future.completeExceptionally(e);
        }
        return future;
    }

    /**
     * 会话断开（串行执行）。
     *
     * @param userId 玩家
     */
    public void offline(long userId) {
        String roomId = playerRoom.get(userId);
        Room room = roomId == null ? null : rooms.get(roomId);
        if (room != null) {
            submit(roomId, () -> room.offline(userId));
        }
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
     */
    public void close() {
        closed = true;
        List<Room> snapshot = new ArrayList<>(rooms.values());
        for (Room room : snapshot) {
            try {
                executor.submit(room.roomId(), () -> room.dismiss("managerClose"));
            } catch (RuntimeException e) {
                // 关服链路：actor 可能已停，房间状态随进程消失，不阻塞其它房间。
            }
        }
        rooms.clear();
        playerRoom.clear();
    }

    /**
     * 由房间在解散时回调，清掉两张表并记一次解散指标。
     *
     * <p>可能来自 {@code submit} 任务结束的清理，也可能来自计时器回调（回收 / 结算超时）里的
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

    private void submit(String roomId, Runnable task) {
        ensureOpen();
        Room room = rooms.get(roomId);
        if (room == null) {
            throw new IllegalArgumentException("房间不存在: " + roomId);
        }
        try {
            executor.submit(roomId, () -> {
                try {
                    task.run();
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
            });
        } catch (RuntimeException e) {
            // 邮箱满 / 运行时关闭：调用方看到失败，不静默丢弃。
            throw new IllegalStateException("房间忙，任务被拒: " + roomId, e);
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
     * 按 roomId 串行执行房间任务；拒绝时抛 {@link java.util.concurrent.RejectedExecutionException}。
     */
    @FunctionalInterface
    public interface RoomExecutor {
        void submit(String roomId, Runnable task);
    }

    /**
     * 为房间创建副作用出口（推送实现）。
     */
    @FunctionalInterface
    public interface LinksFactory {
        RoomLinks create(String roomId, RoomType roomType);
    }

    /**
     * 结算端口：房间结算后产出事实（必须幂等，见设计 §8）。
     *
     * <p>端口拿到的是已经展开到玩家的 {@link SettlementFact}：座位号在房间侧就映射成了
     * {@code userId}，接收方（游戏服）不需要认识房间的座位表。
     */
    @FunctionalInterface
    public interface SettlementPort {
        void settled(SettlementFact fact);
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
            for (com.zyd.game.misc.room.core.Seat seat : room.seats()) {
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
            // 计时器回调（空闲回收 / 结算超时）不经过 submit 的 finally，必须在这里摘表。
            onRoomDismissed(room);
            delegate.publishDismissed(room, reason);
        }

        @Override
        public void publishError(long userId, int resultConst, String message) {
            delegate.publishError(userId, resultConst, message);
        }
    }
}
