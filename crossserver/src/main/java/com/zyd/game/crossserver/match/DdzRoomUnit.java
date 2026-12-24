package com.zyd.game.crossserver.match;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.random.RandomGenerator;

import com.zyd.game.crossserver.CrossActorDispatcher;
import com.zyd.game.crossserver.GameServerGateway;
import com.zyd.game.crossserver.WarZoneUnit;
import com.zyd.game.gameserver.module.doudizhu.DoudizhuHandler;
import com.zyd.game.misc.room.core.JoinResult;
import com.zyd.game.misc.room.core.Room;
import com.zyd.game.misc.room.core.RoomType;
import com.zyd.game.misc.room.core.TimerScheduler;
import com.zyd.game.misc.room.runtime.RoomManager;
import com.zyd.game.rpc.match.RoomCalls;
import com.zyd.game.rpc.match.RoomEnterCodec;
import com.zyd.game.rpc.match.RoomEnterReply;
import com.zyd.game.rpc.match.RoomEnterRequest;

/**
 * <b>{@code ddz-room} 的一个逻辑战区单元</b>：承载跨服斗地主房间。
 *
 * <p><b>为什么房间实例在这个单元里</b>：房间状态（座位、阶段、计时器代数）必须只有一个权威副本。
 * 放在跨服分片 actor 里，所有游戏服经 RPC 访问同一份；放在游戏服里则「同一桌的玩家连不同游戏服」
 * 时会出现多个副本。单元随分片租约迁移，失联时 {@link #onFenced()} 停服。
 *
 * <p><b>执行模型</b>：{@link RoomManager#submit} 的任务投回本单元所在的分片 actor 串行执行；
 * 进房请求本身也由宿主投到该 actor，所以 {@code RoomManager} 看到的永远是单线程。
 *
 * <p><b>推送回源</b>：{@link CrossRoomLinks} 经通道 C 通知玩家所属游戏服；离线时丢推送，
 * 重连由进房重放全量状态恢复。
 *
 * <p><b>结算落库</b>：{@link SettlementForwardingPort} 把结算事实按座位回源到各玩家所属游戏服，
 * 由游戏服按 {@code (roundId, userId)} 幂等入账（P3）。跨服自身不写玩家库。
 */
final class DdzRoomUnit implements WarZoneUnit {

    /** 房型 id：客户端建 / 进房时传它。 */
    static final String ROOM_TYPE_ID = "doudizhu";

    /** 斗地主一桌人数。 */
    static final int SEATS = 3;

    private static final long BID_TIMEOUT_MS = 15_000L;
    private static final long PLAY_TIMEOUT_MS = 20_000L;

    private static final RoomEnterCodec ENTER_CODEC = new RoomEnterCodec();

    private final RoomManager manager;

    /** userId → 所在区服：推送寻址与离线通知用。 */
    private final Map<Long, Integer> zoneOfUser = new ConcurrentHashMap<>();

    private volatile boolean fenced;

    /** 生产装配：房间任务投回本 purpose 的分片 Actor。 */
    DdzRoomUnit(CrossActorDispatcher dispatcher, GameServerGateway gateway, RandomGenerator random) {
        this(dispatcher, gateway, random, new com.zyd.game.rpc.warzone.publish.Slf4jLogSink());
    }

    /** 生产装配（可注入日志出口，用例断言回源日志用）。 */
    DdzRoomUnit(CrossActorDispatcher dispatcher, GameServerGateway gateway, RandomGenerator random,
                com.zyd.game.base.util.LogSink logSink) {
        this.manager = new RoomManager(
                executorOf(dispatcher),
                (roomId, type) -> new CrossRoomLinks(gateway, zoneOfUser),
                // 读 fenced 字段而不是捕获构造时的值：Fence 是运行期发生的。
                new SettlementForwardingPort(gateway, zoneOfUser, () -> fenced, logSink),
                timers(dispatcher),
                System::currentTimeMillis,
                random);
    }

    /**
     * 可注入装配：执行器 / 推送出口 / 结算端口 / 计时器由调用方给。
     *
     * <p>用例用它注入同步执行器与记录型出口，断言不依赖 actor 运行时与协议描述符池；
     * 生产路径见 {@link #DdzRoomUnit(CrossActorDispatcher, GameServerGateway, RandomGenerator)}。
     */
    DdzRoomUnit(RoomManager.RoomExecutor executor, RoomManager.LinksFactory linksFactory,
                RoomManager.SettlementPort settlementPort, TimerScheduler.Factory timers, RandomGenerator random) {
        this.manager = new RoomManager(
                executor, linksFactory, settlementPort, timers, System::currentTimeMillis, random);
    }

    /** 把「按 roomId 串行投递」接到分片 Actor。 */
    private static RoomManager.RoomExecutor executorOf(CrossActorDispatcher dispatcher) {
        return (roomId, task) -> dispatcher.call(dispatcher.shardActor(0), () -> {
            task.run();
            return null;
        });
    }

    @Override
    public void onLoad() {
        manager.registerRoomType(new RoomType(ROOM_TYPE_ID, DoudizhuHandler.GAME_TYPE, SEATS, SEATS, 0,
                Map.of(DoudizhuHandler.TIMEOUT_BID, BID_TIMEOUT_MS,
                        DoudizhuHandler.TIMEOUT_PLAY, PLAY_TIMEOUT_MS)));
        manager.registerGameHandler(new DoudizhuHandler(BID_TIMEOUT_MS, PLAY_TIMEOUT_MS));
    }

    @Override
    public void onDraining() {
        // 房间还在对局：不再接新的进房请求（handle 里拒绝），已在桌的可以打完。
    }

    @Override
    public void onFlushBeforeHandoff() {
        // P2：房间状态只在内存，交接即丢（设计里明说：切主后旧桌不迁移，玩家重连回新桌）。
    }

    @Override
    public void onUnload() {
        manager.close();
        zoneOfUser.clear();
    }

    @Override
    public void onFenced() {
        // 代次已被推进：停止一切写入，旧实例不得再回源或改状态。
        fenced = true;
        manager.close();
        zoneOfUser.clear();
    }

    @Override
    public byte[] handle(String operation, byte[] payload) {
        if (RoomCalls.OPERATION_ENTER.equals(operation)) {
            RoomEnterRequest request = (RoomEnterRequest) ENTER_CODEC.decodeRequest(payload)[0];
            return ENTER_CODEC.encodeReply(enter(request));
        }
        throw new IllegalArgumentException("ddz-room 不支持操作：" + operation);
    }

    /** 进房 / 重连：幂等。 */
    RoomEnterReply enter(RoomEnterRequest request) {
        if (fenced) {
            return new RoomEnterReply(false, -1, "NOT_OWNER");
        }
        if (request.userId() <= 0 || request.roomId() == null || request.roomId().isBlank()) {
            return new RoomEnterReply(false, -1, "INVALID_ARGUMENT");
        }
        zoneOfUser.put(request.userId(), request.zoneId());
        Room room = manager.room(request.roomId());
        if (room == null) {
            return new RoomEnterReply(false, -1, "ROOM_NOT_FOUND");
        }
        JoinResult result = await(manager.join(request.roomId(), request.userId()));
        if (result != JoinResult.JOINED && result != JoinResult.REJOINED) {
            return new RoomEnterReply(false, -1, result.name());
        }
        return new RoomEnterReply(true, seatOf(room, request.userId()), "OK");
    }

    /** 建房（房主占 0 号座）；P2 供匹配单元凑桌后调用，也供用例直接建。 */
    String createRoom(long ownerUserId) {
        return manager.createRoom(ownerUserId, ROOM_TYPE_ID);
    }

    /** 座位号（找不到返回 -1）。 */
    static int seatOf(Room room, long userId) {
        return room.seats().stream().filter(s -> s.userId() == userId).findFirst()
                .map(s -> s.index()).orElse(-1);
    }

    /** 房间表（用例断言用）。 */
    RoomManager manager() {
        return manager;
    }

    /** 区服映射（用例断言推送去向用；生产由 {@link CrossRoomLinks} 内部共享同一份）。 */
    Map<Long, Integer> zoneOfUser() {
        return zoneOfUser;
    }

    /**
     * 计时器：到期任务投回分片 actor。
     *
     * <p><b>为什么不用真实调度线程</b>：P2 的单元活在分片 actor 里，到期必须回到同一条串行上下文；
     * 这里用一个单线程的守护调度器把任务投回去（代数过期仍由 {@code Room} 自己判断）。
     */
    private static TimerScheduler.Factory timers(CrossActorDispatcher dispatcher) {
        java.util.concurrent.ScheduledExecutorService scheduler =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "ddz-room-timer");
                    thread.setDaemon(true);
                    return thread;
                });
        return roomId -> new TimerScheduler() {
            @Override
            public TimerHandle scheduleOnce(long delayMillis, Runnable task) {
                java.util.concurrent.ScheduledFuture<?> future = scheduler.schedule(
                        () -> dispatcher.call(dispatcher.shardActor(0), () -> {
                            task.run();
                            return null;
                        }), Math.max(0L, delayMillis), java.util.concurrent.TimeUnit.MILLISECONDS);
                return () -> future.cancel(false);
            }
        };
    }

    private static <T> T await(CompletableFuture<T> future) {
        return future.join();
    }
}
