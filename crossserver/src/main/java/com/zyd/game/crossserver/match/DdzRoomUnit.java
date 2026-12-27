package com.zyd.game.crossserver.match;

import com.zyd.game.rpc.warzone.publish.Slf4jLogSink;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.random.RandomGenerator;
import java.util.function.Supplier;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.crossserver.CrossActorDispatcher;
import com.zyd.game.crossserver.CrossServerMetrics;
import com.zyd.game.crossserver.GameServerGateway;
import com.zyd.game.crossserver.WarZoneUnit;
import com.zyd.game.crossserver.room.ShardRoomExecutor;
import com.zyd.game.gameserver.module.doudizhu.DoudizhuHandler;
import com.zyd.game.misc.room.core.GameCommand;
import com.zyd.game.misc.room.core.JoinResult;
import com.zyd.game.misc.room.core.Room;
import com.zyd.game.misc.room.core.RoomMetrics;
import com.zyd.game.misc.room.core.RoomType;
import com.zyd.game.misc.room.core.TimerScheduler;
import com.zyd.game.misc.room.runtime.LinksFactory;
import com.zyd.game.misc.room.runtime.RoomExecutor;
import com.zyd.game.misc.room.runtime.RoomManager;
import com.zyd.game.misc.room.runtime.SettlementPort;
import com.zyd.game.rpc.match.CrossResultCodes;
import com.zyd.game.rpc.match.RoomCalls;
import com.zyd.game.rpc.match.RoomCommandReply;
import com.zyd.game.rpc.match.RoomCreateCodec;
import com.zyd.game.rpc.match.RoomCreateReply;
import com.zyd.game.rpc.match.RoomCreateRequest;
import com.zyd.game.rpc.match.RoomEnterCodec;
import com.zyd.game.rpc.match.RoomEnterReply;
import com.zyd.game.rpc.match.RoomEnterRequest;
import com.zyd.game.rpc.match.RoomGameCommandCodec;
import com.zyd.game.rpc.match.RoomGameCommandRequest;
import com.zyd.game.rpc.match.RoomLeaveCodec;
import com.zyd.game.rpc.match.RoomLeaveRequest;
import com.zyd.game.rpc.match.RoomNextRoundCodec;
import com.zyd.game.rpc.match.RoomNextRoundRequest;
import com.zyd.game.rpc.match.RoomReadyCodec;
import com.zyd.game.rpc.match.RoomReadyRequest;
import com.zyd.game.rpc.match.RoomTicketEnterCodec;
import com.zyd.game.rpc.match.RoomTicketEnterReply;
import com.zyd.game.rpc.match.RoomTicketEnterRequest;
import com.zyd.game.rpc.ticket.RoomTicket;
import com.zyd.game.rpc.ticket.RoomTicketStore;

/**
 * <b>{@code ddz-room} 的一个逻辑战区单元</b>：承载跨服斗地主房间。
 *
 * <p><b>为什么房间实例在这个单元里</b>：房间状态（座位、阶段、计时器代数）必须只有一个权威副本。
 * 放在跨服分片 actor 里，所有游戏服经 RPC 访问同一份；放在游戏服里则「同一桌的玩家连不同游戏服」
 * 时会出现多个副本。单元随分片租约迁移，失联时 {@link #onFenced()} 停服。
 *
 * <p><b>执行模型</b>：{@link RoomManager#submit} 的任务投回本单元所在的分片 actor 串行执行；
 * 进房 / 建房请求本身也由宿主投到该 actor，所以 {@code RoomManager} 看到的永远是单线程。
 *
 * <p><b>建房幂等</b>：{@code room.create} 以匹配单元的 {@code matchId} 为幂等键；同一桌的每个
 * 游戏服都会各自调一次，第一次真正建房并分配 {@code roomId}，后两次拿回同一个 {@code roomId}。
 *
 * <p><b>代次校验</b>：单元记着创建时宿主给的 {@code ownerEpoch}。{@code room.enter} 带请求方路由表里
 * 看到的代次，不一致回 {@code NOT_OWNER}（语义与路由层一致：调用方据此刷新路由，不自动重发）。
 *
 * <p><b>推送回源</b>：{@link CrossRoomLinks} 经通道 C 通知玩家所属游戏服（带 userId 上下文）；
 * 离线时丢推送，重连由进房重放全量状态恢复 —— 不做离线邮件补偿（推送是实时投影，不是可后补的账）。
 *
 * <p><b>结算落库</b>：{@link SettlementForwardingPort} 把结算事实按座位回源到各玩家所属游戏服，
 * 由游戏服按 {@code (roundId, userId)} 幂等入账（P3）。跨服自身不写玩家库。
 *
 * <p><b>指标</b>：由 {@link CrossServerMetrics} 双出口（结构化日志 + 可选 Micrometer）；未注入时
 * 只按日志出口记录（字段 {@code metrics} 为 {@code null} 时不注册任何计量器）。
 *
 * <p><b>票据入口（A5-L）</b>：{@link #enterByTicket} 用一次性票据进房（Redis GETDEL 消费）。
 * 路径 A 的 {@link #enter} 不消费票据、只校验 {@code leaseEpoch}，两者互不影响。
 */
final class DdzRoomUnit implements WarZoneUnit {

    /** 房型 id：客户端建 / 进房时传它。 */
    static final String ROOM_TYPE_ID = "doudizhu";

    /** 斗地主一桌人数。 */
    static final int SEATS = 3;

    private static final long BID_TIMEOUT_MS = 15_000L;
    private static final long PLAY_TIMEOUT_MS = 20_000L;

    private static final RoomEnterCodec ENTER_CODEC = new RoomEnterCodec();
    private static final RoomTicketEnterCodec TICKET_ENTER_CODEC = new RoomTicketEnterCodec();
    private static final RoomCreateCodec CREATE_CODEC = new RoomCreateCodec();
    private static final RoomLeaveCodec LEAVE_CODEC = new RoomLeaveCodec();
    private static final RoomReadyCodec READY_CODEC = new RoomReadyCodec();
    private static final RoomNextRoundCodec NEXT_ROUND_CODEC = new RoomNextRoundCodec();
    private static final RoomGameCommandCodec GAME_COMMAND_CODEC = new RoomGameCommandCodec();

    private static final LogSink NOOP_LOG = (level, event, fields) -> {
    };

    private final RoomManager manager;

    /** userId → 所在区服：推送寻址与离线通知用。 */
    private final Map<Long, Integer> zoneOfUser = new ConcurrentHashMap<>();

    /** 匹配桌标识 → 房号：{@code room.create} 幂等键。 */
    private final Map<String, String> roomIdByMatch = new ConcurrentHashMap<>();

    /** 本单元持有租约时的代次；0 = 未装配（单测直接构造的默认值，不做代次校验）。 */
    private final long ownerEpoch;

    /** 一次性房间票据存储（A5-L）；{@code null} = 本部署未接票据 Redis（带票请求回 TICKET_UNAVAILABLE）。 */
    private final RoomTicketStore ticketStore;

    /** 跨服指标出口；{@code null} = 不记跨服指标（只按 RoomMetrics 记）。 */
    private final CrossServerMetrics serverMetrics;

    private final LogSink logSink;

    /**
     * 生产装配的执行器（宿主分片 Actor + Actor 上下文内联）；注入执行的单测里为 {@code null}。
     *
     * <p><b>为什么需要上下文标记</b>：宿主把每个 RPC 处理器投到分片 Actor 上执行，而
     * {@link RoomManager} 又通过执行器投递房间任务。若在 Actor 线程里再向同一个 Actor
     * {@code call} 并 {@code join()}，就是自己等自己 —— 因此 {@code handle} 与计时器回调
     * 都经 {@link ShardRoomExecutor} 标记为 Actor 上下文，房间任务直接内联执行。
     */
    private final ShardRoomExecutor shardExecutor;

    private volatile boolean fenced;

    /** 生产装配（房间任务投回本 purpose 的分片 Actor）。 */
    DdzRoomUnit(CrossActorDispatcher dispatcher, GameServerGateway gateway, RandomGenerator random) {
        this(dispatcher, gateway, random, new Slf4jLogSink(), 0L, null, null);
    }

    /** 生产装配（宿主传入租约代次与日志出口）。 */
    DdzRoomUnit(CrossActorDispatcher dispatcher, GameServerGateway gateway, RandomGenerator random,
                LogSink logSink, long ownerEpoch) {
        this(dispatcher, gateway, random, logSink, ownerEpoch, null, null);
    }

    /**
     * 生产装配（模块级注入票据存储与指标）。
     *
     * <p>{@code metrics} 同时充当房间框架的 {@link RoomMetrics} 与跨服指标出口；{@code null} 时
     * 房间事件仍写结构化日志（{@code CrossServerMetrics} 日志出口），但不注册任何 Micrometer 计量器。
     */
    DdzRoomUnit(CrossActorDispatcher dispatcher, GameServerGateway gateway, RandomGenerator random,
                LogSink logSink, long ownerEpoch, RoomTicketStore ticketStore, CrossServerMetrics metrics) {
        ShardRoomExecutor executor = new ShardRoomExecutor(dispatcher, 0);
        this.shardExecutor = executor;
        this.manager = new RoomManager(
                executor,
                (roomId, type) -> new CrossRoomLinks(gateway, zoneOfUser),
                // 读 fenced 字段而不是捕获构造时的值：Fence 是运行期发生的。
                new SettlementForwardingPort(gateway, zoneOfUser, () -> fenced, logSink, metrics),
                timers(executor, logSink),
                System::currentTimeMillis,
                random,
                metrics == null ? new CrossServerMetrics(null, logSink) : metrics);
        this.ownerEpoch = ownerEpoch;
        this.ticketStore = ticketStore;
        this.serverMetrics = metrics;
        this.logSink = logSink == null ? NOOP_LOG : logSink;
    }

    /**
     * 可注入装配：执行器 / 推送出口 / 结算端口 / 计时器由调用方给。
     *
     * <p>用例用它注入同步执行器与记录型出口，断言不依赖 actor 运行时与协议描述符池；
     * 生产路径见 {@link #DdzRoomUnit(CrossActorDispatcher, GameServerGateway, RandomGenerator, LogSink, long, RoomTicketStore, CrossServerMetrics)}。
     */
    DdzRoomUnit(RoomExecutor executor, LinksFactory linksFactory,
                SettlementPort settlementPort, TimerScheduler.Factory timers, RandomGenerator random) {
        this(executor, linksFactory, settlementPort, timers, random, 0L, RoomMetrics.NOOP, null, null);
    }

    /** 可注入装配（带代次与指标；用例验证代次校验 / 指标可见用）。 */
    DdzRoomUnit(RoomExecutor executor, LinksFactory linksFactory,
                SettlementPort settlementPort, TimerScheduler.Factory timers, RandomGenerator random,
                long ownerEpoch, RoomMetrics metrics) {
        this(executor, linksFactory, settlementPort, timers, random, ownerEpoch, metrics, null, null);
    }

    /** 可注入装配（带代次 / 指标 / 票据存储 / 跨服指标；A5-L 票据用例用）。 */
    DdzRoomUnit(RoomExecutor executor, LinksFactory linksFactory,
                SettlementPort settlementPort, TimerScheduler.Factory timers, RandomGenerator random,
                long ownerEpoch, RoomMetrics metrics, RoomTicketStore ticketStore,
                CrossServerMetrics serverMetrics) {
        this.shardExecutor = null;
        this.manager = new RoomManager(
                executor, linksFactory, settlementPort, timers, System::currentTimeMillis, random,
                metrics == null ? RoomMetrics.NOOP : metrics);
        this.ownerEpoch = ownerEpoch;
        this.ticketStore = ticketStore;
        this.serverMetrics = serverMetrics;
        this.logSink = NOOP_LOG;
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
        roomIdByMatch.clear();
    }

    @Override
    public void onFenced() {
        // 代次已被推进：停止一切写入，旧实例不得再回源或改状态。
        fenced = true;
        manager.close();
        zoneOfUser.clear();
        roomIdByMatch.clear();
        if (serverMetrics != null) {
            serverMetrics.leaseFenced(RoomCalls.PURPOSE);
        }
    }

    @Override
    public byte[] handle(String operation, byte[] payload) {
        if (shardExecutor != null) {
            return shardExecutor.callInActor(() -> handleOnActor(operation, payload));
        }
        return handleOnActor(operation, payload);
    }

    private byte[] handleOnActor(String operation, byte[] payload) {
        if (RoomCalls.OPERATION_CREATE.equals(operation)) {
            RoomCreateRequest request = (RoomCreateRequest) CREATE_CODEC.decodeRequest(payload)[0];
            return CREATE_CODEC.encodeReply(create(request));
        }
        if (RoomCalls.OPERATION_ENTER.equals(operation)) {
            RoomEnterRequest request = (RoomEnterRequest) ENTER_CODEC.decodeRequest(payload)[0];
            return ENTER_CODEC.encodeReply(enter(request));
        }
        if (RoomCalls.OPERATION_ENTER_BY_TICKET.equals(operation)) {
            RoomTicketEnterRequest request = (RoomTicketEnterRequest) TICKET_ENTER_CODEC.decodeRequest(payload)[0];
            return TICKET_ENTER_CODEC.encodeReply(enterByTicket(request));
        }
        // 语义化操作：客户端命令字（2_2/2_3/2_4/3_*）不再透传给跨服，每个操作各自编解码。
        if (RoomCalls.OPERATION_LEAVE.equals(operation)) {
            RoomLeaveRequest request = (RoomLeaveRequest) LEAVE_CODEC.decodeRequest(payload)[0];
            return LEAVE_CODEC.encodeReply(roomAction(request.roomId(), request.userId(),
                    () -> manager.leave(request.roomId(), request.userId()), CrossResultCodes.NOT_IN_ROOM));
        }
        if (RoomCalls.OPERATION_READY.equals(operation)) {
            RoomReadyRequest request = (RoomReadyRequest) READY_CODEC.decodeRequest(payload)[0];
            return READY_CODEC.encodeReply(roomAction(request.roomId(), request.userId(),
                    () -> manager.ready(request.roomId(), request.userId()), CrossResultCodes.ILLEGAL_PHASE));
        }
        if (RoomCalls.OPERATION_NEXT_ROUND.equals(operation)) {
            RoomNextRoundRequest request = (RoomNextRoundRequest) NEXT_ROUND_CODEC.decodeRequest(payload)[0];
            return NEXT_ROUND_CODEC.encodeReply(roomAction(request.roomId(), request.userId(), () -> {
                manager.voteNextRound(request.roomId(), request.userId());
                return CompletableFuture.completedFuture(Boolean.TRUE);
            }, CrossResultCodes.COMMAND_FAILED));
        }
        if (RoomCalls.OPERATION_GAME_COMMAND.equals(operation)) {
            RoomGameCommandRequest request = (RoomGameCommandRequest) GAME_COMMAND_CODEC.decodeRequest(payload)[0];
            return GAME_COMMAND_CODEC.encodeReply(gameCommand(request));
        }
        throw new IllegalArgumentException("room 不支持操作：" + operation);
    }

    /**
     * 语义化房间操作（{@code room.leave} / {@code room.ready} / {@code room.nextRound}）：按房号投给房间。
     *
     * <p>游戏规则错误仍由插件经 {@code 3_200} 推给犯错者；这里只表达「房间 / 代次 / 参数是否受理」。
     */
    private RoomCommandReply roomAction(String roomId, long userId, Supplier<CompletableFuture<Boolean>> action,
                                        String refusedCode) {
        String rejected = rejectCode(roomId, userId);
        if (rejected != null) {
            return new RoomCommandReply(false, rejected);
        }
        try {
            return Boolean.TRUE.equals(await(action.get()))
                    ? new RoomCommandReply(true, CrossResultCodes.OK)
                    : new RoomCommandReply(false, refusedCode);
        } catch (RuntimeException e) {
            return new RoomCommandReply(false, CrossResultCodes.COMMAND_FAILED);
        }
    }

    /** 语义操作公共前置校验：通过返回 {@code null}，否则返回拒绝码。 */
    private String rejectCode(String roomId, long userId) {
        if (fenced) {
            return CrossResultCodes.NOT_OWNER;
        }
        if (userId <= 0 || roomId == null || roomId.isBlank()) {
            return CrossResultCodes.INVALID_ARGUMENT;
        }
        return manager.room(roomId) == null ? CrossResultCodes.ROOM_NOT_FOUND : null;
    }

    /**
     * 游戏内命令（{@code room.gameCommand}）：通用层不解析 {@code gameCmd} 与负载字节，
     * 原样作为 {@link GameCommand} 投给房间，由游戏插件按协议描述符自己解析。
     */
    private RoomCommandReply gameCommand(RoomGameCommandRequest request) {
        if (ownerEpoch > 0 && request.leaseEpoch() > 0 && request.leaseEpoch() != ownerEpoch) {
            return new RoomCommandReply(false, CrossResultCodes.NOT_OWNER);
        }
        if (request.gameCmd() == null || request.gameCmd().isBlank()) {
            return new RoomCommandReply(false, CrossResultCodes.INVALID_ARGUMENT);
        }
        String rejected = rejectCode(request.roomId(), request.userId());
        if (rejected != null) {
            return new RoomCommandReply(false, rejected);
        }
        try {
            await(manager.command(request.roomId(), request.userId(),
                    new GameCommand(request.userId(), request.gameCmd(), request.payload())));
            return new RoomCommandReply(true, CrossResultCodes.OK);
        } catch (RuntimeException e) {
            return new RoomCommandReply(false, CrossResultCodes.COMMAND_FAILED);
        }
    }

    /**
     * 按匹配桌建房（{@code matchId} 幂等）：第一次建房并分配 {@code roomId}，之后回同一个房号。
     */
    RoomCreateReply create(RoomCreateRequest request) {
        if (fenced) {
            return new RoomCreateReply(false, "", CrossResultCodes.NOT_OWNER);
        }
        if (request.ownerUserId() <= 0 || request.matchId() == null || request.matchId().isBlank()
                || request.roomType() == null || request.roomType().isBlank()) {
            return new RoomCreateReply(false, "", CrossResultCodes.INVALID_ARGUMENT);
        }
        String existing = roomIdByMatch.get(request.matchId());
        if (existing != null && manager.room(existing) != null) {
            return new RoomCreateReply(false, existing, CrossResultCodes.OK);
        }
        try {
            String roomId = manager.createRoom(request.ownerUserId(), request.roomType());
            roomIdByMatch.put(request.matchId(), roomId);
            return new RoomCreateReply(true, roomId, CrossResultCodes.OK);
        } catch (IllegalArgumentException e) {
            // 未注册的房型：客户端 / 配置传错，按参数非法回。
            return new RoomCreateReply(false, "", CrossResultCodes.INVALID_ARGUMENT);
        } catch (IllegalStateException e) {
            // RoomManager 已关闭（排空 / 被 Fence）或执行器拒绝。
            return new RoomCreateReply(false, "", CrossResultCodes.NOT_OWNER);
        }
    }

    /** 进房 / 重连：幂等。 */
    RoomEnterReply enter(RoomEnterRequest request) {
        if (fenced) {
            return new RoomEnterReply(false, -1, CrossResultCodes.NOT_OWNER);
        }
        if (ownerEpoch > 0 && request.leaseEpoch() > 0 && request.leaseEpoch() != ownerEpoch) {
            // 调用方拿到的是旧代次路由：回 NOT_OWNER 让它刷新，而不是悄悄按新主口径进房。
            return new RoomEnterReply(false, -1, CrossResultCodes.NOT_OWNER);
        }
        if (request.userId() <= 0 || request.roomId() == null || request.roomId().isBlank()) {
            return new RoomEnterReply(false, -1, CrossResultCodes.INVALID_ARGUMENT);
        }
        zoneOfUser.put(request.userId(), request.zoneId());
        Room room = manager.room(request.roomId());
        if (room == null) {
            return new RoomEnterReply(false, -1, CrossResultCodes.ROOM_NOT_FOUND);
        }
        JoinResult result = await(manager.join(request.roomId(), request.userId()));
        if (result != JoinResult.JOINED && result != JoinResult.REJOINED) {
            return new RoomEnterReply(false, -1, result.name());
        }
        return new RoomEnterReply(true, seatOf(room, request.userId()), CrossResultCodes.OK);
    }

    /**
     * 凭一次性房间票据进房（A5-L）：消费票据（GETDEL）后按票内绑定的
     * {@code userId / roomId / leaseEpoch} 进房占座。
     *
     * <p><b>为什么用票内字段而不是请求字段</b>：调用方（未来是路径 B 网关）只持有 nonce，
     * 票内的身份与房号由游戏服签发时绑定；跨服不认识会话，不能相信请求方另填 userId。
     *
     * <p><b>票被消费即作废</b>：即使后续因代次过期（{@code NOT_OWNER}）或房间不存在被拒，
     * 该票也已从 Redis 取走 —— 单次票的应有语义，旧票不能再用，需由游戏服重签。
     */
    RoomTicketEnterReply enterByTicket(RoomTicketEnterRequest request) {
        if (fenced) {
            return RoomTicketEnterReply.rejected(CrossResultCodes.NOT_OWNER);
        }
        if (request.zoneId() <= 0) {
            return RoomTicketEnterReply.rejected(CrossResultCodes.INVALID_ARGUMENT);
        }
        if (request.nonce() == null || request.nonce().isBlank()) {
            ticketOutcome("invalid");
            return RoomTicketEnterReply.rejected(CrossResultCodes.TICKET_INVALID);
        }
        if (ticketStore == null) {
            ticketOutcome("unavailable");
            return RoomTicketEnterReply.rejected(CrossResultCodes.TICKET_UNAVAILABLE);
        }
        RoomTicketStore.Consumption consumed = ticketStore.consume(request.nonce());
        if (!consumed.accepted()) {
            return switch (consumed.rejectReason()) {
                case REPLAYED -> {
                    ticketOutcome("replayed");
                    yield RoomTicketEnterReply.rejected(CrossResultCodes.TICKET_REPLAYED);
                }
                case EXPIRED -> {
                    ticketOutcome("expired");
                    yield RoomTicketEnterReply.rejected(CrossResultCodes.TICKET_EXPIRED);
                }
                case BAD_TICKET -> {
                    ticketOutcome("invalid");
                    yield RoomTicketEnterReply.rejected(CrossResultCodes.TICKET_INVALID);
                }
                case UNAVAILABLE -> {
                    ticketOutcome("unavailable");
                    yield RoomTicketEnterReply.rejected(CrossResultCodes.TICKET_UNAVAILABLE);
                }
            };
        }
        RoomTicket ticket = consumed.ticket();
        if (ownerEpoch > 0 && ticket.leaseEpoch() != ownerEpoch) {
            // 票里绑的是签发时的代次：切主后旧票作废，需要游戏服按新路由重签。
            ticketOutcome("not-owner");
            return new RoomTicketEnterReply(false, -1, CrossResultCodes.NOT_OWNER, ticket.roomId(), ticket.leaseEpoch());
        }
        Room room = manager.room(ticket.roomId());
        if (room == null) {
            ticketOutcome("room-not-found");
            return new RoomTicketEnterReply(false, -1, CrossResultCodes.ROOM_NOT_FOUND, ticket.roomId(), ticket.leaseEpoch());
        }
        zoneOfUser.put(ticket.userId(), request.zoneId());
        JoinResult result = await(manager.join(ticket.roomId(), ticket.userId()));
        if (result != JoinResult.JOINED && result != JoinResult.REJOINED) {
            ticketOutcome("rejected");
            return new RoomTicketEnterReply(false, -1, result.name(), ticket.roomId(), ticket.leaseEpoch());
        }
        ticketOutcome("ok");
        return new RoomTicketEnterReply(true, seatOf(room, ticket.userId()), CrossResultCodes.OK, ticket.roomId(),
                ticket.leaseEpoch());
    }

    /** 票据消费结论：优先走跨服指标出口（日志 + 计数），未注入时至少留一条结构化日志。 */
    private void ticketOutcome(String result) {
        if (serverMetrics != null) {
            serverMetrics.ticketConsumed(result);
        } else {
            logSink.log(LogLevel.DEBUG, CrossServerMetrics.EVENT_TICKET_CONSUMED, Logs.fields("result", result));
        }
    }

    /** 建房（房主占 0 号座）；用例直接建桌时用。 */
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

    /** 当前租约代次（用例断言用）。 */
    long ownerEpoch() {
        return ownerEpoch;
    }

    /** 区服映射（用例断言推送去向用；生产由 {@link CrossRoomLinks} 内部共享同一份）。 */
    Map<Long, Integer> zoneOfUser() {
        return zoneOfUser;
    }

    /**
     * 计时器：到期任务投回房间执行器（分片 Actor 串行上下文）。
     *
     * <p><b>调度线程只负责触发</b>：到期后 {@code executor.execute} 异步投递（已在 Actor 上下文则内联），
     * 不在平台调度线程上 {@code call().join()} 等待 Actor；代数过期仍由 {@code Room} 自己判断。
     */
    private static TimerScheduler.Factory timers(RoomExecutor executor, LogSink logSink) {
        LogSink sink = logSink == null ? NOOP_LOG : logSink;
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ddz-room-timer");
            thread.setDaemon(true);
            return thread;
        });
        return roomId -> new TimerScheduler() {
            @Override
            public TimerHandle scheduleOnce(long delayMillis, Runnable task) {
                ScheduledFuture<?> future = scheduler.schedule(() ->
                        executor.execute(roomId, () -> {
                            task.run();
                            return null;
                        }).whenComplete((ignored, error) -> {
                            if (error != null) {
                                sink.log(LogLevel.WARN, CrossServerMetrics.EVENT_TIMER_FAILED, Logs.fields(
                                        "roomId", roomId,
                                        "error", error.getClass().getSimpleName() + " - " + error.getMessage()));
                            }
                        }), Math.max(0L, delayMillis), TimeUnit.MILLISECONDS);
                return () -> future.cancel(false);
            }
        };
    }

    private static <T> T await(CompletableFuture<T> future) {
        return future.join();
    }
}
